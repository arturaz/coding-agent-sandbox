// Shared sandboxed HTTP MCP servers (nix/module/shared-mcp.nix): one peer sandboxed
// daemon per (server, workspace), shared by all coding agents in that workspace.
//
// Two subcommands:
// - `agent-mcp-host`: runs on the host, invoked by socat for each connection on the
//   session's `shared-mcp.sock`. Validates the server name against its allowlist,
//   manages per-workspace daemon leases (`flock`) and immediate shutdown when the last
//   lease closes, and relays raw connections to `daemon.sock`.
// - `agent-mcp <server>`: runs in an agent's MCP config (`.mcp.json`,
//   `.codex/config.toml`, `.agents/mcp_config.json`), both inside `agent-sandbox` (via
//   `$AGENT_SANDBOX_SOCKETS/shared-mcp.sock`) and outside it (`claude-work`,
//   `unsandboxed`). Holds a lease, forwards an ephemeral loopback port to the daemon,
//   and runs `mcp-proxy` for stdio <-> HTTP translation.
// See docs/agent-sandbox.md.
package agentsandbox.mcp

import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import scala.concurrent.duration.*
import scala.scalanative.posix.unistd
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The name of a shared MCP server in `programs.agent-sandbox.sharedMcp`. */
object McpServerName extends TextNewtype
type McpServerName = McpServerName.Type

/** The HTTP path of the MCP endpoint on the server (e.g. `/mcp`). */
object McpEndpoint extends TextNewtype
type McpEndpoint = McpEndpoint.Type

/** The HTTP transport passed to `mcp-proxy --transport`. */
enum McpTransport:
  case StreamableHttp
  case Sse

  def cliValue: String = this match
    case StreamableHttp => "streamablehttp"
    case Sse            => "sse"

object McpTransport:
  given upickle.default.Reader[McpTransport] = upickle.default.reader[String].map {
    case "streamablehttp" => StreamableHttp
    case "sse"            => Sse
    case other            => throw upickle.core.Abort(show"unknown MCP transport: $other")
  }

/** The settings for one shared MCP server.
  *
  * @param daemon
  *   The peer sandbox wrapper that runs the HTTP MCP server and exposes `daemon.sock`.
  * @param endpoint
  *   The HTTP path on the server (e.g. `/mcp`).
  * @param transport
  *   The HTTP transport (`streamablehttp` or `sse`).
  * @param readyTimeout
  *   How long to wait for `daemon.sock` to accept connections after starting `daemon`.
  */
final case class ServerSpec(
    daemon: os.Path,
    endpoint: McpEndpoint,
    transport: McpTransport,
    readyTimeout: Seconds
) derives upickle.default.Reader

object ServerSpec:
  given upickle.default.Reader[Map[McpServerName, ServerSpec]] =
    upickle.default.reader[Map[String, ServerSpec]].map(_.map((name, spec) => McpServerName(name) -> spec))

/** The settings nix/module/sandbox.nix writes for `agent-mcp-host`. */
final case class HostConfig(
    stateDir: os.Path,
    socat: os.Path,
    servers: Map[McpServerName, ServerSpec]
) derives upickle.default.Reader

/** The settings nix/module/sandbox.nix writes for `agent-mcp`. */
final case class ClientConfig(
    stateDir: os.Path,
    socket: os.RelPath,
    socat: os.Path,
    mcpProxy: os.Path,
    servers: Map[McpServerName, ServerSpec]
) derives upickle.default.Reader

/** How the start of a shared MCP daemon ended (`DaemonManager.waitReady`). */
enum Readiness:
  /** `daemon.sock` accepts connections. */
  case Ready

  /** All processes of the daemon stopped before `daemon.sock` accepted connections. */
  case Exited

  /** `daemon.sock` did not accept connections within `readyTimeout`. */
  case TimedOut

/** What `agent-mcp` runs: the stdio-to-HTTP bridge, or a single relayed socket
  * connection invoked by local socat (`--connect`).
  */
enum McpAction:
  case Bridge(server: McpServerName)
  case Connect(server: McpServerName)

/** The state files and socket path for one `(server, workspace)` daemon instance. */
final case class DaemonPaths(root: os.Path, socket: UnixSocketPath):
  val lock: os.Path = root / "lock"
  val leasesDir: os.Path = root / "leases"
  val sockDir: os.Path = socket.unwrap / os.up
  val pidFile: os.Path = root / "daemon.pid"
  val logFile: os.Path = root / "daemon.log"
  val proxyLog: os.Path = root / "proxy.log"

object DaemonPaths:
  private val socketName = "daemon.sock"

  /** Short 64-bit FNV-1a hash of `(server, project)` so paths stay short for `sun_path`. */
  private def instanceHash(server: McpServerName, project: os.Path): os.RelPath =
    val bytes = show"${server.unwrap}\u0000$project".getBytes("UTF-8")
    val hash = bytes.foldLeft(0xcbf29ce484222325L)((h, b) => (h ^ (b & 0xffL)) * 0x100000001b3L)
    os.RelPath(String.format("%016x", hash))

  def of(stateDir: os.Path, server: McpServerName, project: os.Path): IO[Either[Message, DaemonPaths]] = IO {
    val hash = instanceHash(server, project)
    val root = stateDir / show"${server.unwrap}-$hash"
    val runtimeSocket = sys.env
      .get("XDG_RUNTIME_DIR")
      .filter(_.startsWith("/"))
      .map(dir => os.Path(dir) / "agent-sandbox" / "mcp" / hash / socketName)
      .flatMap(UnixSocketPath.parse(_).toOption)
    val socket = runtimeSocket match
      case Some(valid) => Right(valid)

      case None =>
        val uid = unistd.getuid().toLong
        UnixSocketPath.parse(os.root / "tmp" / show"agent-sandbox-mcp-$uid" / hash / socketName)
    socket.map(DaemonPaths(root, _))
  }

/** Manages the lifecycle of per-workspace shared MCP daemons on the host. */
object DaemonManager:

  /** Environment variable through which `agent-sandbox` receives the daemon socket
    * directory for a peer MCP daemon sandbox.
    */
  val daemonSocketDirVar: EnvVar = EnvVar("AGENT_SANDBOX_DAEMON_SOCKET_DIR")

  /** How long to wait for a daemon process group to exit after SIGTERM before SIGKILL. */
  private val stopWait: Seconds = Seconds(5)

  /** Acquires a lease for `(server, project)`, starting the peer sandboxed daemon if
    * not already running, and returns the path to `daemon.sock`. When released, removes
    * the lease and immediately stops the daemon if no other live leases remain.
    */
  def withLease(paths: DaemonPaths, spec: ServerSpec, project: os.Path): Resource[IO, UnixSocketPath] =
    val leaseFile = paths.leasesDir / show"${unistd.getpid()}-${System.nanoTime()}"
    for
      _ <- Files.exclusiveLock(leaseFile)
      _ <- Resource.make(ensureRunning(paths, spec, project))(_ => releaseLease(paths, leaseFile))
    yield paths.socket

  private def ensureRunning(paths: DaemonPaths, spec: ServerSpec, project: os.Path): IO[Unit] =
    Files.exclusiveLock(paths.lock).use { _ =>
      UnixSocket.canConnect(paths.socket).flatMap {
        case true => IO.unit

        case false =>
          for
            _ <- IO.blocking {
              os.makeDir.all(paths.sockDir / os.up, perms = "rwx------")
              os.makeDir.all(paths.sockDir, perms = "rwx------")
              val _ = os.remove(paths.socket.unwrap)
            }
            pid <- Proc.spawnDetached(
              CommandWords(Vector(spec.daemon.toString)),
              project,
              paths.logFile,
              Env(Map(daemonSocketDirVar.unwrap -> paths.sockDir.toString))
            )
            _ <- Files.writeWhole(paths.pidFile, show"${pid.unwrap}\n")
            readiness <- waitReady(paths, pid, spec.readyTimeout)
            _ <- readiness match
              case Readiness.Ready => IO.unit

              case Readiness.Exited =>
                IO.raiseError(
                  java.io.IOException(show"shared MCP daemon stopped before it was ready (see ${paths.logFile}).")
                )

              case Readiness.TimedOut =>
                Proc.stopProcessGroup(pid, stopWait) >>
                  IO.raiseError(
                    java.io.IOException(
                      show"shared MCP daemon did not become ready within ${spec.readyTimeout.unwrap}s (see ${paths.logFile})."
                    )
                  )
          yield ()
      }
    }

  private def waitReady(paths: DaemonPaths, pid: Pid, timeout: Seconds): IO[Readiness] =
    val maxAttempts = timeout.unwrap * 10
    def loop(left: Int): IO[Readiness] =
      UnixSocket.canConnect(paths.socket).flatMap {
        case true => IO.pure(Readiness.Ready)

        case false if left <= 0 => IO.pure(Readiness.TimedOut)

        case false =>
          Proc.isProcessGroupAlive(pid).flatMap {
            case false => IO.pure(Readiness.Exited)

            case true => IO.sleep(100.millis) >> loop(left - 1)
          }
      }
    loop(maxAttempts)

  private def releaseLease(paths: DaemonPaths, ownLease: os.Path): IO[Unit] =
    Files.exclusiveLock(paths.lock).use { _ =>
      for
        _ <- IO.blocking { val _ = os.remove(ownLease) }
        others <- IO.blocking(
          if os.isDir(paths.leasesDir) then os.list(paths.leasesDir).toVector.filter(_ != ownLease)
          else Vector.empty
        )
        live <- others.filterA { file =>
          Files.isLocked(file).flatTap {
            case false => IO.blocking { val _ = os.remove(file) }

            case true => IO.unit
          }
        }
        _ <-
          if live.isEmpty then stopDaemon(paths)
          else IO.unit
      yield ()
    }

  private def stopDaemon(paths: DaemonPaths): IO[Unit] =
    Files.readIfExists(paths.pidFile).flatMap {
      case Some(text) =>
        val stop = text.trim.toIntOption.map(Pid(_)).traverse_(Proc.stopProcessGroup(_, stopWait))
        stop >> IO.blocking {
          val _ = os.remove(paths.pidFile)
          val _ = os.remove(paths.socket.unwrap)
        }

      case None =>
        IO.blocking { val _ = os.remove(paths.socket.unwrap) }
    }

/** Host-side supervisor (`agent-mcp-host`), invoked by socat on `shared-mcp.sock`. */
object Host:
  val name: CommandName = CommandName("agent-mcp-host")

  val command: Command[Unit] =
    Service.configCommand(name, Help("Manage shared sandboxed MCP servers for coding agents."))

  private def readLine: IO[Option[String]] = IO.blocking {
    val buf = new java.lang.StringBuilder()
    @scala.annotation.tailrec
    def loop(): Option[String] =
      val b = System.in.read()
      if b == -1 then if buf.length() == 0 then None else Some(buf.toString)
      else if b == '\n' then Some(buf.toString)
      else
        buf.append(b.toChar)
        loop()
    loop()
  }

  private def writeLine(line: String): IO[Unit] = IO.blocking {
    System.out.write((line + "\n").getBytes("UTF-8"))
    System.out.flush()
  }

  private def drainStdin: IO[Unit] = IO.blocking {
    while System.in.read() != -1 do ()
  }

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[HostConfig](command, cliArgs).await
    val actionOpt = readLine.liftToScript.await
    val serverOpt = readLine.liftToScript.await
    (actionOpt, serverOpt) match
      case (Some(action), Some(rawName)) =>
        val server = McpServerName(rawName)
        config.servers.get(server) match
          case None =>
            if action == "lease" then writeLine(show"ERR unknown shared MCP server: $rawName").liftToScript.await
            ExitCode.Error

          case Some(spec) =>
            val cwd = IO(os.pwd).liftToScript.await
            val project = VcsRoot.of(cwd).liftToScript.await.getOrElse(cwd)
            val paths = DaemonPaths.of(config.stateDir, server, project).liftToScript.await.orFail.await
            action match
              case "connect" =>
                Proc.exec(CommandWords(Vector(config.socat.toString, "-lf", "/dev/null", "-", show"UNIX-CONNECT:${paths.socket}"))).await

              case "lease" =>
                DaemonManager
                  .withLease(paths, spec, project)
                  .use(_ => writeLine("OK") >> drainStdin)
                  .attempt
                  .liftToScript
                  .await match
                  case Right(()) => ExitCode.Success

                  case Left(err) =>
                    writeLine(show"ERR ${Option(err.getMessage).getOrElse(err.toString)}").liftToScript.await
                    ExitCode.Error

              case other =>
                writeLine(show"ERR unknown action: $other").liftToScript.await
                ExitCode.Error

      case _ => ExitCode.Error
  }

/** Client command (`agent-mcp <server>`), run by coding agents' MCP configs. */
object Main:
  val name: CommandName = CommandName("agent-mcp")

  val socketsVar: EnvVar = EnvVar("AGENT_SANDBOX_SOCKETS")

  val command: Command[McpAction] =
    val connect = Opts.flag("connect", "Relay one connection to the host MCP supervisor (internal).").orFalse
    val server = Opts.argument[String]("server").map(McpServerName(_))
    Command(name.unwrap, "Connect a coding agent's stdio MCP client to a shared sandboxed HTTP MCP server.")(
      (connect, server).mapN((isConnect, s) => if isConnect then McpAction.Connect(s) else McpAction.Bridge(s))
    )

  private def withRemoteLease(socat: os.Path, hostSocket: os.Path, server: McpServerName): Resource[IO, Unit] =
    Proc
      .running(
        os.proc(socat, "-lf", "/dev/null", "-", show"UNIX-CONNECT:$hostSocket"),
        os.pwd,
        stdin = os.Pipe,
        stdout = os.Pipe,
        stderr = Proc.devNull
      )
      .evalMap { proc =>
        IO.blocking {
          proc.stdin.write(show"lease\n${server.unwrap}\n".getBytes("UTF-8"))
          proc.stdin.flush()
          Option(proc.stdout.readLine())
        }.flatMap {
          case Some("OK") => IO.unit

          case Some(line) =>
            IO.raiseError(java.io.IOException(show"shared MCP server ${server.unwrap} failed: $line"))

          case None =>
            IO.raiseError(java.io.IOException(show"agent-mcp-host closed the lease connection for ${server.unwrap}."))
        }
      }

  private def waitForLoopback(port: Port, timeout: Seconds): IO[Boolean] =
    val attempts = timeout.unwrap * 20
    def loop(left: Int): IO[Boolean] =
      canConnectLoopback(port).flatMap {
        case true => IO.pure(true)

        case false if left <= 0 => IO.pure(false)

        case false => IO.sleep(50.millis) >> loop(left - 1)
      }
    loop(attempts)

  private def runProxy(config: ClientConfig, spec: ServerSpec, localPort: Port, logFile: os.Path): IO[ExitStatus] =
    val url = show"http://127.0.0.1:${localPort.value}${spec.endpoint.unwrap}"
    val pid = Pid(unistd.getpid())
    Files.append(logFile, show"[$pid] starting mcp-proxy ($url)\n") >>
      Files
        .teeStderr(logFile, pid)
        .use { stderr =>
          Proc.status(
            os.proc(config.mcpProxy, "--debug", "--transport", spec.transport.cliValue, url),
            os.pwd,
            stderr = stderr
          )
        }
        .flatTap(status => Files.append(logFile, show"[$pid] mcp-proxy exited with $status\n"))

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, action) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[ClientConfig](file).await
    action match
      case McpAction.Connect(server) =>
        failUnless(config.servers.contains(server))(msg"unknown shared MCP server: ${server.unwrap}.").await
        val socketsDir = IO(sys.env.get(socketsVar.unwrap).filter(_.nonEmpty)).liftToScript.await
          .toRight(msg"${socketsVar.unwrap} is not set.")
          .orFail
          .await
        val hostSocket = UnixSocketPath.parse(os.Path(socketsDir) / config.socket).orFail.await
        val fd = UnixSocket
          .connect(hostSocket)
          .liftToScript
          .await
          .toRight(msg"could not connect to $hostSocket.")
          .orFail
          .await
        val written = UnixSocket.writeAll(fd, show"connect\n${server.unwrap}\n").liftToScript.await
        if !written then
          UnixSocket.close(fd).liftToScript.await
          fail[ExitCode](msg"could not send connect header to $hostSocket.").await
        else
          Proc.exec(CommandWords(Vector(config.socat.toString, "-lf", "/dev/null", "-", show"FD:${fd.unwrap}"))).await

      case McpAction.Bridge(server) =>
        val spec = config.servers
          .get(server)
          .toRight(
            msg"unknown shared MCP server: ${server.unwrap}. Configured: ${config.servers.keys.map(_.unwrap).toVector.sorted.mkString(", ")}."
          )
          .orFail
          .await
        val localPort = freeLoopbackPort
          .liftToScript
          .await
          .toRight(msg"no free loopback port for agent-mcp.")
          .orFail
          .await
        val cwd = IO(os.pwd).liftToScript.await
        val project = VcsRoot.of(cwd).liftToScript.await.getOrElse(cwd)
        val paths = DaemonPaths.of(config.stateDir, server, project).liftToScript.await.orFail.await
        val socketsDirOpt = IO(sys.env.get(socketsVar.unwrap).filter(_.nonEmpty)).liftToScript.await
        val status = socketsDirOpt match
          case Some(socketsDir) =>
            val hostSocket = os.Path(socketsDir) / config.socket
            val self = IO(sys.env.get("SCRIPTS_COMMAND").filter(_.nonEmpty))
              .liftToScript
              .await
              .toRight(msg"SCRIPTS_COMMAND is not set.")
              .orFail
              .await
            val relay = for
              _ <- withRemoteLease(config.socat, hostSocket, server)
              _ <- Proc.running(
                os.proc(
                  config.socat,
                  "-lf",
                  "/dev/null",
                  show"TCP-LISTEN:${localPort.value},bind=127.0.0.1,fork,reuseaddr",
                  show"EXEC:$self --connect ${server.unwrap}"
                ),
                os.pwd,
                stdin = os.Path("/dev/null"),
                stdout = Proc.devNull,
                stderr = Proc.devNull,
                env = Env.empty
              )
            yield ()
            relay
              .use(_ => waitForLoopback(localPort, Seconds(5)) >> runProxy(config, spec, localPort, paths.proxyLog))
              .attempt
              .liftToScript
              .await
              .leftMap(e => msg"${Option(e.getMessage).getOrElse(e.toString)}")
              .orFail
              .await

          case None =>
            val relay = for
              daemonSocket <- DaemonManager.withLease(paths, spec, project)
              _ <- Proc.running(
                os.proc(
                  config.socat,
                  "-lf",
                  "/dev/null",
                  show"TCP-LISTEN:${localPort.value},bind=127.0.0.1,fork,reuseaddr",
                  show"UNIX-CONNECT:$daemonSocket"
                ),
                os.pwd,
                stdin = os.Path("/dev/null"),
                stdout = Proc.devNull,
                stderr = Proc.devNull,
                env = Env.empty
              )
            yield ()
            relay
              .use(_ => waitForLoopback(localPort, Seconds(5)) >> runProxy(config, spec, localPort, paths.proxyLog))
              .attempt
              .liftToScript
              .await
              .leftMap(e => msg"${Option(e.getMessage).getOrElse(e.toString)}")
              .orFail
              .await
        status.toExitCode
  }
