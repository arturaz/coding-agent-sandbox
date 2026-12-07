// Read-only commands on remote hosts over ssh (the flags `--ssh-ro-linux <host>` and
// `--ssh-ro-macos <host>` of agent-mode and agent-shell): the hosts of a session, how
// they go from agent-mode to agent-sandbox and agent-host-command, the options that
// keep ssh from opening a way back to this machine, the quoting of a command for the
// host's shell, and the probe of a host that agent-sandbox runs before the start.
// agent-host-command (outside the sandbox) runs the commands. See
// docs/agent-sandbox.md.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*
import com.monovore.decline.Opts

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
  case Linux extends RemotePlatform(FlagName("ssh-ro-linux"), KernelName("Linux"))

  case Macos extends RemotePlatform(FlagName("ssh-ro-macos"), KernelName("Darwin"))

object RemotePlatform:
  given Show[RemotePlatform] = Show.show(_.flag.word.unwrap)

  given upickle.default.ReadWriter[RemotePlatform] = upickle.default.readwriter[String].bimap(
    _.toString,
    name => values.find(_.toString == name).getOrElse(throw IllegalArgumentException(show"Unknown RemotePlatform: $name"))
  )

/** A host of `--ssh-ro-linux` or `--ssh-ro-macos`. */
final case class RemoteHost(host: SshDestination, platform: RemotePlatform) derives upickle.default.ReadWriter

object RemoteSsh:

  /** The hosts of the session, as JSON, from agent-mode and agent-shell to
    * agent-sandbox, and from agent-sandbox (after the probe) to agent-host-command.
    * Both run outside the sandbox: the agent cannot set it.
    */
  val hostsEnvVar: EnvVar = EnvVar("AGENT_SANDBOX_SSH_RO")

  /** The names of the hosts, with a space between them, in the sandbox: the agent's
    * `ssh` (`remoteSsh` in nix/module/sandbox.nix) sends a command for one of them to
    * agent-host-command of the hosts. It grants nothing: agent-host-command reads
    * [[hostsEnvVar]].
    */
  val agentHostsEnvVar: EnvVar = EnvVar("AGENT_SANDBOX_SSH_RO_HOSTS")

  /** The file of the answers "for this session" of the dialog, outside the sandbox,
    * from agent-sandbox to agent-host-command. Not set: no such answers.
    */
  val sessionRulesEnvVar: EnvVar = EnvVar("AGENT_SANDBOX_SSH_SESSION_RULES")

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

  /** The repeatable flags `--ssh-ro-linux <host>` and `--ssh-ro-macos <host>` of
    * agent-mode and agent-shell.
    */
  val opts: Opts[Vector[RemoteHost]] =
    def of(platform: RemotePlatform): Opts[Vector[RemoteHost]] =
      val help = platform match
        case RemotePlatform.Linux => "Let the agent run read-only commands on this Linux host over ssh (`ssh <host> <command>`)."

        case RemotePlatform.Macos => "Let the agent run read-only commands on this macOS host over ssh (`ssh <host> <command>`)."
      Opts
        .options[String](platform.flag.unwrap, help, metavar = "host")
        .orEmpty
        .mapValidated(_.toVector.traverse(raw => SshDestination.parse(raw).leftMap(_.unwrap).toValidatedNel))
        .map(_.map(RemoteHost(_, platform)))
    (of(RemotePlatform.Linux), of(RemotePlatform.Macos)).tupled.mapValidated((linux, macos) =>
      check(linux ++ macos).leftMap(_.unwrap).toValidatedNel
    )

  /** `hosts` without repeats. Fails when a host has two systems. */
  def check(hosts: Vector[RemoteHost]): Either[Message, Vector[RemoteHost]] =
    val unique = hosts.distinct
    unique.groupBy(_.host).find((_, of) => of.size > 1) match
      case Some((host, _)) =>
        Left(msg"The host $host is in --ssh-ro-linux and in --ssh-ro-macos. Give it with the flag of its system only.")

      case None => Right(unique)

  /** The environment that gives `hosts` to agent-sandbox ([[hostsEnvVar]]). Nothing
    * without hosts.
    */
  def env(hosts: Vector[RemoteHost]): Env =
    if hosts.isEmpty then Env.empty else Env(Map(hostsEnvVar.unwrap -> upickle.default.write(hosts)))

  /** The hosts in [[hostsEnvVar]]: none when it is not set. */
  val fromEnv: IO[Either[Message, Vector[RemoteHost]]] =
    IO(sys.env.get(hostsEnvVar.unwrap).filter(_.nonEmpty)).map {
      case None => Right(Vector.empty)

      case Some(json) =>
        scala.util
          .Try(upickle.default.read[Vector[RemoteHost]](json))
          .toEither
          .leftMap(e => msg"$hostsEnvVar is not a list of hosts: ${String.valueOf(e.getMessage)}.")
          .flatMap(check)
    }

  /** The flags that give `hosts` again, for the command that resumes a session. */
  def words(hosts: Vector[RemoteHost]): Vector[CliWord] =
    hosts.flatMap(h => Vector(h.platform.flag.word, CliWord(h.host.unwrap)))

  /** The words that run `command` on `host`: ssh with [[safeOptions]], without input
    * (`-n`). After `--`, ssh reads no more options. ssh gives the host's shell
    * `command` as it is.
    */
  def sshWords(ssh: os.Path, host: SshDestination, command: CommandLine): Vector[CliWord] =
    CliWord.of(ssh, "-n") ++ safeOptions ++ CliWord.of("--", host.unwrap, command.unwrap)

  /** The probe of a host: it changes nothing. A POSIX shell prints the kernel's name,
    * then the text in single quotes as it is: it expands nothing in them, and `'\''`
    * puts a quote in them. Another shell (fish, csh, the shell of a device) fails or
    * prints other text. Then quotes (`CommandLine.ofAllQuoted`) do not keep the agent's
    * words from that shell, and the start stops.
    */
  val probe: CommandLine = CommandLine("""(set -e; printf '%s\n%s\n' "$(uname -s)" 'ok:$HOME:$(false):`false`:a'\''b')""")

  /** The second line of the output of [[probe]] in a POSIX shell. */
  val probeAnswer: String = "ok:$HOME:$(false):`false`:a'b"

  /** Whether the output of [[probe]] on `host` shows a POSIX shell on the system of
    * the flag.
    */
  def checkProbe(host: RemoteHost, status: ExitStatus, output: Stdout): Either[Message, Unit] =
    output.unwrap.linesIterator.toVector match
      case _ if !status.isSuccess =>
        Left(msg"ssh to ${host.host} failed (exit status $status). Make sure that `ssh ${host.host}` works without a question: the host's key is in your known_hosts, and your key or ssh agent logs in.")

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
