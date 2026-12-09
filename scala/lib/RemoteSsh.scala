// Commands and copies on remote hosts over ssh (the flags `--ssh-linux <host>`,
// `--ssh-macos <host>` and `--scp <host>` of agent-mode and agent-shell): the hosts of
// a session, how they go from agent-mode to agent-sandbox and agent-host-command, the
// options that keep ssh from opening a way back to this machine, the quoting of a
// command for the host's shell, and the probes of a host that agent-sandbox runs before
// the start. agent-host-command (outside the sandbox) runs the commands and the copies.
// See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*
import com.monovore.decline.Opts
import scodec.bits.ByteVector

/** Where ssh connects to, as the user gives it: a host of the user's ssh settings, a
  * host name, or `<user>@<host>`. No `-` first (ssh would read an option), and no
  * spaces or characters that a shell reads.
  */
object SshDestination extends MatchingText("[A-Za-z0-9][A-Za-z0-9._@:-]{0,254}".r, Noun("an ssh host"))
type SshDestination = SshDestination.Type

/** The name of a kernel as `uname -s` prints it (`Linux`, `Darwin`). */
object KernelName extends TextNewtype
type KernelName = KernelName.Type

/** The system of a remote host. It has its own read-only commands
  * (`remoteSystemCommands` in nix/module/host-commands.nix): an option can show other
  * data on another system (`ps -e` shows the environment of the processes on macOS).
  *
  * @param flag
  *   The flag of agent-mode that gives a host of this system.
  * @param kernel
  *   What `uname -s` prints on the host.
  */
enum RemotePlatform(val flag: FlagName, val kernel: KernelName):
  case Linux extends RemotePlatform(FlagName("ssh-linux"), KernelName("Linux"))

  case Macos extends RemotePlatform(FlagName("ssh-macos"), KernelName("Darwin"))

object RemotePlatform:
  given Show[RemotePlatform] = Show.show(_.flag.word.unwrap)

  given upickle.default.ReadWriter[RemotePlatform] = upickle.default.readwriter[String].bimap(
    _.toString,
    name => values.find(_.toString == name).getOrElse(throw IllegalArgumentException(show"Unknown RemotePlatform: $name"))
  )

/** A host of `--ssh-linux` or `--ssh-macos`. */
final case class RemoteHost(host: SshDestination, platform: RemotePlatform) derives upickle.default.ReadWriter

/** The remote hosts of a session.
  *
  * @param ssh
  *   The hosts of `--ssh-linux` and `--ssh-macos`. Each also gets scp when it has SFTP.
  * @param scp
  *   The hosts of `--scp`. The start fails when one has no SFTP.
  */
final case class RemoteHosts(ssh: Vector[RemoteHost], scp: Vector[SshDestination]) derives upickle.default.ReadWriter:
  def isEmpty: Boolean = ssh.isEmpty && scp.isEmpty

  /** The flags that give these hosts again, for the command that resumes a session. */
  def words: Vector[CliWord] =
    ssh.flatMap(h => Vector(h.platform.flag.word, CliWord(h.host.unwrap))) ++
      scp.flatMap(h => Vector(RemoteSsh.scpFlag.word, CliWord(h.unwrap)))

object RemoteHosts:
  val empty: RemoteHosts = RemoteHosts(Vector.empty, Vector.empty)

object RemoteSsh:

  /** The options of ssh for a remote host: no question (no password, and only a host
    * key that known_hosts has), no forwarding, no tunnel, no command on this machine,
    * and no terminal. On the command line, they win over the user's ssh settings.
    */
  val safeOptions: Vector[CliWord] = Vector(
    "BatchMode=yes",
    "StrictHostKeyChecking=yes",
    "UpdateHostKeys=no",
    "ForwardAgent=no",
    "ForwardX11=no",
    "ClearAllForwardings=yes",
    "Tunnel=no",
    "PermitLocalCommand=no",
    "RequestTTY=no"
  ).flatMap(option => CliWord.of("-o", option))

  /** The flag `--scp <host>`. */
  val scpFlag: FlagName = FlagName("scp")

  /** The flags of the hosts, for messages. */
  val flagsText: String = "--ssh-linux, --ssh-macos or --scp"

  /** The repeatable flags `--ssh-linux <host>`, `--ssh-macos <host>` and `--scp <host>`
    * of agent-mode and agent-shell.
    */
  val opts: Opts[RemoteHosts] =
    def hosts(flag: FlagName, help: String): Opts[Vector[SshDestination]] =
      Opts
        .options[String](flag.unwrap, help, metavar = "host")
        .orEmpty
        .mapValidated(_.toVector.traverse(raw => SshDestination.parse(raw).leftMap(_.unwrap).toValidatedNel))
    def of(platform: RemotePlatform): Opts[Vector[RemoteHost]] =
      val help = platform match
        case RemotePlatform.Linux =>
          "Let the agent run read-only commands on this Linux host over ssh (`ssh <host> <command>`), and copy files with scp."

        case RemotePlatform.Macos =>
          "Let the agent run read-only commands on this macOS host over ssh (`ssh <host> <command>`), and copy files with scp."
      hosts(platform.flag, help).map(_.map(RemoteHost(_, platform)))
    val scp = hosts(scpFlag, "Let the agent copy files to and from this host with scp (SFTP). Each copy asks you first.")
    (of(RemotePlatform.Linux), of(RemotePlatform.Macos), scp).tupled.mapValidated((linux, macos, copy) =>
      check(RemoteHosts(linux ++ macos, copy)).leftMap(_.unwrap).toValidatedNel
    )

  /** `hosts` without repeats. Fails when a host has two systems. */
  def check(hosts: RemoteHosts): Either[Message, RemoteHosts] =
    val unique = hosts.ssh.distinct
    unique.groupBy(_.host).find((_, of) => of.size > 1) match
      case Some((host, _)) =>
        Left(msg"The host $host is in --ssh-linux and in --ssh-macos. Give it with the flag of its system only.")

      case None => Right(RemoteHosts(unique, hosts.scp.distinct))

  /** The environment that gives `hosts` to agent-sandbox ([[SandboxEnvVar.Remote]]).
    * Nothing without hosts.
    */
  def env(hosts: RemoteHosts): Env =
    if hosts.isEmpty then Env.empty else Env(Map(SandboxEnvVar.Remote.name -> upickle.default.write(hosts)))

  /** The hosts in [[SandboxEnvVar.Remote]]: none when it is not set. */
  val fromEnv: IO[Either[Message, RemoteHosts]] =
    IO(sys.env.get(SandboxEnvVar.Remote.name).filter(_.nonEmpty)).map {
      case None => Right(RemoteHosts.empty)

      case Some(json) =>
        scala.util
          .Try(upickle.default.read[RemoteHosts](json))
          .toEither
          .leftMap(e => msg"${SandboxEnvVar.Remote} is not a list of hosts: ${String.valueOf(e.getMessage)}.")
          .flatMap(check)
    }

  /** The environment that gives the hosts of scp after the probes ([[SandboxEnvVar.ScpHosts]]),
    * to agent-host-command and to `scp` in the sandbox.
    */
  def scpEnv(hosts: Vector[SshDestination]): Env =
    Env(Map(SandboxEnvVar.ScpHosts.name -> upickle.default.write(hosts)))

  /** The hosts in [[SandboxEnvVar.ScpHosts]]: none when it is not set. */
  val scpFromEnv: IO[Either[Message, Vector[SshDestination]]] =
    IO(sys.env.get(SandboxEnvVar.ScpHosts.name).filter(_.nonEmpty)).map {
      case None => Right(Vector.empty)

      case Some(json) =>
        scala.util
          .Try(upickle.default.read[Vector[SshDestination]](json))
          .toEither
          .leftMap(e => msg"${SandboxEnvVar.ScpHosts} is not a list of hosts: ${String.valueOf(e.getMessage)}.")
    }

  /** The words that run `command` on `host`: ssh with [[safeOptions]], without input
    * (`-n`). After `--`, ssh reads no more options. ssh gives the host's shell
    * `command` as it is.
    */
  def sshWords(ssh: os.Path, host: SshDestination, command: CommandLine): Vector[CliWord] =
    CliWord.of(ssh, "-n") ++ safeOptions ++ CliWord.of("--", host.unwrap, command.unwrap)

  /** The words that start the SFTP server of `host` (its subsystem `sftp`): ssh with
    * [[safeOptions]]. Its input and output are SFTP's packets.
    */
  def sftpWords(ssh: os.Path, host: SshDestination): Vector[CliWord] =
    CliWord.of(ssh) ++ safeOptions ++ CliWord.of("-s", "--", host.unwrap, "sftp")

  /** The probe of a host: it changes nothing. A POSIX shell prints the kernel's name,
    * then the text in single quotes as it is: it expands nothing in them, and `'\''`
    * puts a quote in them. Another shell (fish, csh, the shell of a device) fails or
    * prints other text. Then quotes (`CommandLine.ofAllQuoted`) do not keep the agent's
    * words from that shell, and the start stops.
    */
  val probe: CommandLine = CommandLine("""(set -e; printf '%s\n%s\n' "$(uname -s)" 'ok:$HOME:$(false):`false`:a'\''b')""")

  /** The second line of the output of [[probe]] in a POSIX shell. */
  val probeAnswer: String = "ok:$HOME:$(false):`false`:a'b"

  /** Why ssh to `host` failed. */
  private def sshFailed(host: SshDestination, status: ExitStatus): Message =
    msg"ssh to $host failed (exit status $status). Make sure that `ssh $host` works without a question: the host's key is in your known_hosts, and your key or ssh agent logs in."

  /** Whether the output of [[probe]] on `host` shows a POSIX shell on the system of
    * the flag.
    */
  def checkProbe(host: RemoteHost, status: ExitStatus, output: Stdout): Either[Message, Unit] =
    output.unwrap.linesIterator.toVector match
      case _ if !status.isSuccess => Left(sshFailed(host.host, status))

      case Vector(kernel, answer) if answer == probeAnswer =>
        if kernel == host.platform.kernel.unwrap then Right(())
        else
          Left(msg"${host.host} has the kernel $kernel, not ${host.platform.kernel}. Give it with the flag of its system.")

      case _ =>
        Left(msg"The shell of your user on ${host.host} is not a POSIX shell (sh, bash, dash, zsh): it does not read quotes as sh does. Thus the agent's words cannot go to it safely.")

  /** Runs [[probe]] on `host` with `ssh`, at most for `timeout`. ssh's messages go to
    * the terminal.
    */
  def runProbe(ssh: os.Path, host: RemoteHost, timeout: Seconds): IO[Either[Message, Unit]] =
    val words = sshWords(ssh, host.host, probe).map(_.unwrap)
    Proc
      .output(os.proc(words), os.root, stdin = os.Pipe)
      .map(_.some)
      .timeoutTo(timeout.duration, IO.pure(None))
      .map {
        case None => Left(msg"ssh to ${host.host} did not end in ${timeout} seconds.")

        case Some((status, out)) => checkProbe(host, status, out)
      }

  /** Whether the output of the SFTP server of `host` after INIT starts with VERSION. */
  def checkSftp(host: SshDestination, status: ExitStatus, output: ByteVector): Either[Message, Unit] =
    val noSftp = msg"$host has no SFTP server (the ssh subsystem `sftp`). Thus scp cannot copy files to or from it."
    Sftp.frame.decode(output.bits).toOption.map(_.value.kind) match
      case Some(SftpKind.Version) => Right(())

      case Some(_) | None => Left(if status.isSuccess then noSftp else sshFailed(host, status) + " " + noSftp.unwrap)

  /** Reads the first SFTP frame (4-byte length + body) from `in`, or whatever bytes
    * arrived before EOF or an invalid length.
    */
  private def readFirstSftpFrame(in: java.io.InputStream): IO[ByteVector] =
    IO.blocking {
      val header = in.readNBytes(4)
      if header.length < 4 then ByteVector.view(header)
      else
        val length =
          ((header(0) & 0xffL) << 24) | ((header(1) & 0xffL) << 16) | ((header(2) & 0xffL) << 8) | (header(3) & 0xffL)
        if length < 1 || length > Sftp.maxLength then ByteVector.view(header)
        else ByteVector.view(header) ++ ByteVector.view(in.readNBytes(length.toInt))
    }

  /** Starts the SFTP server of `host` with `ssh`, sends INIT and reads the first
    * frame, at most for `timeout`. Keeps stdin open until the server answers (closing
    * stdin right after INIT can make sshd stop sftp-server before VERSION arrives),
    * then closes stdin so the server ends. This changes nothing on the host. ssh's
    * messages go to the terminal.
    */
  def runSftpProbe(ssh: os.Path, host: SshDestination, timeout: Seconds): IO[Either[Message, Unit]] =
    Sftp.init match
      case Left(why) => IO.pure(Left(why))

      case Right(init) =>
        Proc
          .interact(os.proc(sftpWords(ssh, host).map(_.unwrap)), os.root) { p =>
            IO.blocking {
              p.stdin.write(init.toArray)
              p.stdin.flush()
            }.attempt.void >> readFirstSftpFrame(p.stdout)
          }
          .map(_.some)
          .timeoutTo(timeout.duration, IO.pure(None))
          .map {
            case None => Left(msg"The SFTP server of $host did not answer in ${timeout} seconds.")

            case Some((status, out)) => checkSftp(host, status, out)
          }
