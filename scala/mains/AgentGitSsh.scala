// agent-git-ssh and agent-git-ssh-host (nix/module/git-ssh.nix): git in the sandbox
// fetches the repositories of `programs.agent-sandbox.gitReadOnlyRepos` over ssh. It can
// only fetch (git-upload-pack), and only these repositories. ssh, its keys and the
// user's ssh agent stay outside the sandbox.
//
// - `agent-git-ssh`: git's ssh in the sandbox (`GIT_SSH_COMMAND`). It sends git's
//   arguments for ssh and `GIT_PROTOCOL` to its socket in `$AGENT_SANDBOX_SOCKETS`, as
//   one JSON line. When the answer is `OK`, socat connects git's input and output to the
//   socket. When the answer is `ERR <reason>`, it shows the reason and fails.
// - `agent-git-ssh-host`: outside the sandbox. socat runs it for each connection on the
//   socket (`GitSsh` in agent-sandbox), with the connection as its input and output. It
//   parses the request with decline. It refuses all commands but `git-upload-pack
//   '<path>'` of a listed repository, with the user and the port of its settings. Then
//   it answers `OK` and becomes ssh, with options that give the server no way back to
//   this machine. ssh's messages go to the log file, never into git's data.
// See docs/agent-sandbox.md.
package agentsandbox.git_ssh

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Argument, Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** A repository of `programs.agent-sandbox.gitReadOnlyRepos`: `<host>/<path>`, with the
  * path without a leading `/`.
  */
object RepoKey extends TextNewtype
type RepoKey = RepoKey.Type

/** A user on an ssh server. */
object ServerUser extends TextNewtype
type ServerUser = ServerUser.Type

/** An ssh server as git gives it: a name of the user's ssh settings, a DNS name or an
  * address.
  */
object ServerHost extends TextNewtype
type ServerHost = ServerHost.Type

/** The path of a repository in git's command for the server, with its leading `/` when
  * git gives one (`/owner/repo.git` for `ssh://host/owner/repo.git`, `owner/repo.git`
  * for `host:owner/repo.git`). A server can read the two forms as different
  * repositories, thus ssh gets the form that git gave.
  */
object UploadPackPath extends TextNewtype:
  extension (path: UploadPackPath) def withoutSlash: String = path.unwrap.stripPrefix("/")
type UploadPackPath = UploadPackPath.Type

/** The value of `GIT_PROTOCOL` (`version=2`), which ssh sends to the server. */
object GitProtocol extends TextNewtype
type GitProtocol = GitProtocol.Type

/** The settings of one repository (`gitReadOnlyRepos.<host>/<path>`).
  *
  * @param identityFile
  *   The key for this repository. None: ssh uses the user's ssh settings and ssh agent.
  */
final case class RepoRule(user: ServerUser, port: Port, identityFile: Option[os.Path]) derives upickle.default.Reader

object RepoRule:
  given upickle.default.Reader[Map[RepoKey, RepoRule]] =
    upickle.default.reader[Map[String, RepoRule]].map(_.map((key, rule) => RepoKey(key) -> rule))

/** The settings nix/module/git-ssh.nix writes for `agent-git-ssh-host`.
  *
  * @param ssh
  *   The ssh program.
  * @param log
  *   The file that gets ssh's messages and the refused requests.
  */
final case class HostConfig(repos: Map[RepoKey, RepoRule], ssh: os.Path, log: os.Path)
    derives upickle.default.Reader

/** The settings nix/module/git-ssh.nix writes for `agent-git-ssh`.
  *
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param answerWait
  *   How long socat waits for the rest of the data from the server after git closed its
  *   input.
  */
final case class ClientConfig(socket: os.RelPath, socat: os.Path, answerWait: Seconds) derives upickle.default.Reader

/** What `agent-git-ssh` sends to `agent-git-ssh-host`: one JSON line.
  *
  * @param args
  *   git's arguments for ssh.
  * @param gitProtocol
  *   The value of `GIT_PROTOCOL` in the sandbox. None when it is not set.
  */
final case class Request(args: Vector[CliWord], gitProtocol: Option[GitProtocol]) derives upickle.default.ReadWriter

/** The server of an ssh command line: `[<user>@]<host>`.
  *
  * @param user
  *   None: git gave no user. Then ssh uses the user of the repository's settings.
  */
final case class GitServer(user: Option[ServerUser], host: ServerHost)

/** Whether ssh sends `GIT_PROTOCOL` to the server (`-o SendEnv=GIT_PROTOCOL`). */
enum ProtocolEnv:
  case Send
  case Omit

/** The IP version that ssh uses (`-4`, `-6`). */
enum AddressFamily:
  case Any
  case V4
  case V6

/** git's arguments for ssh, parsed.
  *
  * @param port
  *   None: git gave no `-p`. Then the port is [[SshArgs.defaultPort]].
  * @param path
  *   The repository of the command `git-upload-pack '<path>'`.
  */
final case class SshArgs(
    protocolEnv: ProtocolEnv,
    port: Option[Port],
    family: AddressFamily,
    target: GitServer,
    path: UploadPackPath
)

object SshArgs:
  /** The port of ssh when git gives no `-p`. */
  val defaultPort: Port = Port.fromInt(22).getOrElse(sys.error("22 is a port."))

  /** The only `-o` that git gives (with `GIT_SSH_VARIANT=ssh`). */
  private val sendEnv = "SendEnv=GIT_PROTOCOL"

  private val targetPattern = "(?:([a-z_][a-z0-9_.-]*)@)?([A-Za-z0-9][A-Za-z0-9.-]*)".r

  // A part of a repository's path: not `.` or `..`, and no character that a shell
  // or ssh reads (no quote, space, `$` or `;`).
  private val segment = "[A-Za-z0-9_][A-Za-z0-9._-]*"

  private val pathPattern = "/?" + segment + "(?:/" + segment + ")*"

  // git puts the path between single quotes (`git-upload-pack '<path>'`). The words
  // without the quotes are the same command for the shell of the server. One group for
  // each form: Scala Native's regular expressions (RE2) have no backreference.
  private val uploadPackPattern = ("git-upload-pack (?:'(" + pathPattern + ")'|(" + pathPattern + "))").r

  private given Argument[GitServer] = Argument.from("destination") {
    case targetPattern(user, host) => GitServer(Option(user).map(ServerUser(_)), ServerHost(host)).validNel

    case other => show"'$other' is not [user@]host.".invalidNel
  }

  private given Argument[UploadPackPath] = Argument.from("command") {
    case uploadPackPattern(quoted, bare) => UploadPackPath(Option(quoted).getOrElse(bare)).validNel

    case other => show"'$other' is not git-upload-pack '<path>'.".invalidNel
  }

  private val protocolEnv: Opts[ProtocolEnv] =
    Opts
      .options[String]("option", "Only SendEnv=GIT_PROTOCOL.", short = "o")
      .orEmpty
      .mapValidated(options =>
        options.find(_ != sendEnv) match
          case Some(other) => show"ssh -o $other is not allowed.".invalidNel

          case None => (if options.isEmpty then ProtocolEnv.Omit else ProtocolEnv.Send).validNel
      )

  private val port: Opts[Option[Port]] =
    Opts
      .option[Int]("port", "The port of the server.", short = "p")
      .mapValidated(n => Port.fromInt(n).toValidNel(show"$n is not a port."))
      .orNone

  private val family: Opts[AddressFamily] =
    (
      Opts.flag("ipv4", "Only IPv4.", short = "4").orFalse,
      Opts.flag("ipv6", "Only IPv6.", short = "6").orFalse
    ).tupled.mapValidated {
      case (false, false) => AddressFamily.Any.validNel

      case (true, false) => AddressFamily.V4.validNel

      case (false, true) => AddressFamily.V6.validNel

      case (true, true) => "ssh -4 and -6 do not go together.".invalidNel
    }

  private val command: Command[SshArgs] =
    Command("ssh", "git's arguments for ssh.", helpFlag = false)(
      (protocolEnv, port, family, Opts.argument[GitServer](), Opts.argument[UploadPackPath]()).mapN(SshArgs.apply)
    )

  /** Parses git's arguments for ssh. It refuses all options but those of git, and all
    * commands but `git-upload-pack '<path>'`.
    */
  def parse(args: Vector[CliWord]): Either[Message, SshArgs] =
    command
      .parse(args.map(_.unwrap), Map.empty)
      .leftMap(help => msg"git's arguments for ssh are not allowed: ${help.errors.mkString(" ")}.")

/** A fetch that the settings allow.
  *
  * @param gitProtocol
  *   The value of `GIT_PROTOCOL` for ssh. None: ssh does not send it.
  */
final case class Fetch(repo: RepoKey, rule: RepoRule, args: SshArgs, gitProtocol: Option[GitProtocol]):

  /** The ssh command: only this repository's git-upload-pack, with the user and the
    * port of its settings, and no way from the server back to this machine.
    */
  def sshCommand(config: HostConfig): CommandWords =
    // With a key of its own: not the user's ssh settings, other keys or ssh agent.
    val identity = rule.identityFile.fold(Vector.empty[CliWord])(key =>
      CliWord.of("-F", "none", "-i", key, "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none")
    )
    val sendEnv = args.protocolEnv match
      case ProtocolEnv.Send => CliWord.of("-o", "SendEnv=GIT_PROTOCOL")

      case ProtocolEnv.Omit => Vector.empty
    val family = args.family match
      case AddressFamily.Any => Vector.empty

      case AddressFamily.V4 => CliWord.of("-4")

      case AddressFamily.V6 => CliWord.of("-6")
    // `-E`: ssh's messages go to the log, not into the socket. `-T`: no terminal.
    // No question (no password, and only a host key that known_hosts has), no
    // forwarding, and no command on this machine.
    val words = CliWord.of(config.ssh, "-E", config.log, "-T") ++
      Vector(
        "BatchMode=yes",
        "StrictHostKeyChecking=yes",
        "UpdateHostKeys=no",
        "ForwardAgent=no",
        "ForwardX11=no",
        "ClearAllForwardings=yes",
        "Tunnel=no",
        "PermitLocalCommand=no",
        "RequestTTY=no"
      ).flatMap(option => CliWord.of("-o", option)) ++
      identity ++ sendEnv ++ family ++
      CliWord.of("-p", rule.port.value, "-l", rule.user.unwrap, "--", args.target.host.unwrap) ++
      CliWord.of(show"git-upload-pack '${args.path}'")
    CommandWords(words.map(_.unwrap))

  /** `GIT_PROTOCOL` for ssh, when it sends it. */
  def env: Env = Env(gitProtocol.map(p => "GIT_PROTOCOL" -> p.unwrap).toMap)

object Fetch:
  // git sets `version=<n>`.
  private val protocolPattern = "version=[0-9]".r

  /** The fetch of `request`, when the settings allow it. */
  def of(repos: Map[RepoKey, RepoRule], request: Request): Either[Message, Fetch] =
    SshArgs.parse(request.args).flatMap { args =>
      val repo = RepoKey(show"${args.target.host}/${args.path.withoutSlash}")
      repos.get(repo).toRight(msg"$repo is not in programs.agent-sandbox.gitReadOnlyRepos.").flatMap { rule =>
        val user = args.target.user.getOrElse(rule.user)
        val port = args.port.getOrElse(SshArgs.defaultPort)
        val gitProtocol = args.protocolEnv match
          case ProtocolEnv.Send => request.gitProtocol.filter(p => protocolPattern.matches(p.unwrap))

          case ProtocolEnv.Omit => None
        for
          _ <- Either.cond(user.unwrap == rule.user.unwrap, (), msg"the user for $repo is ${rule.user}, not $user.")
          _ <- Either.cond(port == rule.port, (), msg"the port for $repo is ${rule.port.value}, not ${port.value}.")
        yield Fetch(repo, rule, args, gitProtocol)
      }
    }

/** The first line of the answer of `agent-git-ssh-host`. */
object Answer:
  val ok: String = "OK"
  val errPrefix: String = "ERR "

  /** At most this long: a refusal has a short reason. */
  val limit: Bytes = Bytes(4096)

/** `agent-git-ssh-host`, outside the sandbox: socat runs it for each connection. */
object Host:
  val name: CommandName = CommandName("agent-git-ssh-host")

  val command: Command[Unit] =
    Service.configCommand(name, Help("Fetch a listed git repository over ssh for a coding agent in its sandbox."))

  /** At most this long: git's arguments for ssh are short. */
  private val requestLimit = Bytes(65536)

  private def answer(line: String): IO[Unit] =
    UnixSocket.writeAll(FileDescriptor.stdout, show"$line\n").void

  // A log that cannot be written does not keep git from its answer.
  private def log(config: HostConfig, line: String): IO[Unit] =
    Files.append(config.log, show"agent-git-ssh-host: $line\n").attempt.void

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[HostConfig](command, cliArgs).await
    val line = UnixSocket.readLine(FileDescriptor.stdin, requestLimit).liftToScript.await
    val fetch = line
      .toRight(msg"the request is not one line, or it is too long.")
      .flatMap(l =>
        Either
          .catchNonFatal(upickle.default.read[Request](l.unwrap))
          .leftMap(e => msg"the request is not JSON of agent-git-ssh: ${e.getMessage}.")
      )
      .flatMap(Fetch.of(config.repos, _))
    fetch match
      case Left(reason) =>
        (log(config, show"refused: $reason") >> answer(show"${Answer.errPrefix}$reason")).liftToScript.await
        exit[ExitCode](ExitCode.Error).await

      case Right(f) =>
        (log(config, show"fetches ${f.repo}.") >> answer(Answer.ok)).liftToScript.await
        Proc.exec(f.sshCommand(config), env = f.env).await
  }

/** `agent-git-ssh`, git's ssh in the sandbox (`GIT_SSH_COMMAND`). */
object Main:
  val name: CommandName = CommandName("agent-git-ssh")

  val command: Command[CliArgs] =
    Service.argsCommand(name, Help("Fetch a listed git repository over ssh, from the sandbox, through agent-git-ssh-host."))

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readConfig[ClientConfig](file).await
    val dir = UnixSocket.sandboxSockets
      .liftToScript
      .await
      .toRight(msg"${UnixSocket.sandboxSocketsVar} is not set: agent-git-ssh runs only in agent-sandbox.")
      .orFail
      .await
    val socket = UnixSocketPath.parse(dir / config.socket).orFail.await
    val fd = UnixSocket
      .connect(socket)
      .liftToScript
      .await
      .toRight(msg"could not connect to $socket. Only a session with the flag --nix fetches git repositories over ssh.")
      .orFail
      .await
    val gitProtocol = IO(sys.env.get("GIT_PROTOCOL").filter(_.nonEmpty).map(GitProtocol(_))).liftToScript.await
    val request = upickle.default.write(Request(args.unwrap.toVector.map(CliWord(_)), gitProtocol))
    val sent = UnixSocket.writeAll(fd, show"$request\n").liftToScript.await
    failUnless(sent)(msg"could not send the request to $socket.").await
    UnixSocket.readLine(fd, Answer.limit).liftToScript.await.map(_.unwrap) match
      // `-t`: after git closes its input, the server can still send data.
      // `shut-close`: git connects through pipes, so `shutdown` fails on stdout. Closing
      // stdout when the socket ends lets git see EOF and exit instead of waiting `-t`.
      case Some(Answer.ok) =>
        Proc.exec(
          CommandWords(
            Vector(
              config.socat.toString,
              "-lf",
              "/dev/null",
              "-t",
              config.answerWait.show,
              "STDIO,shut-close",
              show"FD:${fd.unwrap}"
            )
          )
        ).await

      case Some(line) if line.startsWith(Answer.errPrefix) =>
        fail[ExitCode](Message(line.stripPrefix(Answer.errPrefix))).await

      case _ => fail[ExitCode](msg"agent-git-ssh-host did not answer.").await
  }
