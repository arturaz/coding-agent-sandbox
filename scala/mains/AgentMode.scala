// agent-mode (nix/module/sandbox.nix): starts a coding agent in one of its
// modes (the `<agent>-mode` commands). `<agent>` alone starts the agent in the sandbox
// (the sandbox mode). Each mode is a command of its own that sandbox.nix makes
// (agent-sandbox, or agent-unsandboxed). Its `--help` tells the danger of each mode,
// what it can reach, examples of the harm it can do, and when to use it. For a mode
// that the agent does not have, the help and the error tell why. `--details` shows
// the exact access of each mode, from the settings of its sandbox. See
// docs/agent-sandbox.md.
package agentsandbox.mode

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** How much harm an agent can do in a mode, when a prompt injection controls it.
  *
  * @param emoji
  *   Its mark in `--help`: green to red.
  * @param styles
  *   Its color in `--help`, on a terminal.
  */
enum Danger(val emoji: Help, val styles: Vector[Style]):
  /** It changes only the project, and sends data only to the listed domains. */
  case Low extends Danger(Help("🟢"), Vector(Style.Green))

  /** It reads more than the project, but sends data only to its API. */
  case Medium extends Danger(Help("🟡"), Vector(Style.Yellow))

  /** It can send the project's data to any server. */
  case High extends Danger(Help("🟠"), Vector(Style.Red))

  /** It can do all that the user can do. */
  case Critical extends Danger(Help("🔴"), Vector(Style.Bold, Style.Red))

object Danger:
  given cats.Show[Danger] = cats.Show.show(_.toString.toLowerCase)

/** What a mode gives the agent, in short, for `--help`. `--details` shows all of it.
  *
  * @param files
  *   The files that the agent reads and writes.
  * @param network
  *   The servers that the agent reaches.
  * @param system
  *   What the agent sees of the system, and what it changes there.
  * @param use
  *   When to use the mode.
  * @param harm
  *   Examples of the harm that the agent can do in the mode, when a prompt injection
  *   controls it.
  */
final case class Summary(danger: Danger, files: Help, network: Help, system: Help, use: Help, harm: Vector[Help])

/** The files that the agent reads in a mode (`files` in modes.nix). */
enum Files derives upickle.default.Reader:
  /** The project, read-write. */
  case Project

  /** All of the user's home, read-only, except `homeHidden`. */
  case Home

/** The network that the agent reaches in a mode (`network` in modes.nix). */
enum Reach derives upickle.default.Reader:
  /** Only the listed domains. */
  case Listed

  /** All of the network. */
  case Open

/** Whether the agent runs the commands that show the system (`system` in modes.nix). */
enum SystemView derives upickle.default.Reader:
  case Hidden, Shown

/** Whether the agent connects to the Nix daemon (`nix` in modes.nix). The daemon
  * builds outside the sandbox, with all of the network.
  */
enum NixBuild derives upickle.default.Reader:
  case Off, Daemon

/** The name of a host that the agent types: `ssh <name> <command>`. */
object SshName extends TextNewtype
type SshName = SshName.Type

/** Where ssh connects to: `<user>@<host>:<port>`. */
object SshTarget extends TextNewtype
type SshTarget = SshTarget.Type

final case class SshHost(name: SshName, target: SshTarget) derives upickle.default.Reader

/** What a mode gives the agent (`capabilitiesOf` in sandbox.nix). From it come the
  * danger and the summary of the mode.
  *
  * @param domains
  *   the domains that only this mode adds to the listed ones.
  * @param ssh
  *   the hosts on which the agent runs any command. Empty: no ssh.
  */
final case class Capabilities(
    files: Files,
    network: Reach,
    system: SystemView,
    nix: NixBuild,
    domains: Vector[ProxyDomain],
    ssh: Vector[SshHost]
) derives upickle.default.Reader:

  def danger: Danger =
    if network == Reach.Open || ssh.nonEmpty || nix == NixBuild.Daemon then Danger.High
    else if files == Files.Home then Danger.Medium
    else Danger.Low

  def summary(use: Help): Summary =
    val filesHelp = files match
      case Files.Project => Help("the project (read-write), the agents' own home. Not your other files.")
      case Files.Home    => Help("all of your home, read-only, except the credentials (ssh, keyrings, logins, browsers).")

    val reach = (files, network) match
      case (_, Reach.Open) => "all of the network. It can send the project's files to any server."
      case (Files.Home, _) => "only its API: all that it reads goes to its vendor."
      case _ => "only the listed domains (by default GitHub and npm read-only, the Nix cache) and its API."

    val more = Option.when(domains.nonEmpty)(show" Also ${domains.mkString(", ")}.")
    val hosts = Option.when(ssh.nonEmpty)(
      show" With ssh, any command on ${ssh.map(h => show"${h.name} (${h.target})").mkString(", ")}."
    )
    val daemon = Option.when(nix == NixBuild.Daemon)(" With the Nix daemon, a build reaches all of the network.")

    val systemHelp = system match
      case SystemView.Hidden => Help("only the sandbox: its own processes, no D-Bus, no ssh agent.")

      case SystemView.Shown =>
        Help("sees the services, the journal, the processes, the network and the disks. Changes nothing (only suspend, with `programs.agent-sandbox.allowSuspend`).")

    val filesHarm = files match
      case Files.Project =>
        Vector(
          Help("It deletes or changes the project's files. Keep a copy outside the sandbox (push the changes)."),
          Help("It puts harmful code into the project (a build script, a test, a dependency). That code runs without the sandbox when you build, test or deploy the project.")
        )

      case Files.Home =>
        Vector(
          Help("It sends your private files (documents, mail, the secrets of other projects) to its vendor."),
          Help("It gives a wrong answer, because a file in your home has a prompt injection. For example, it tells you to delete a file that you need, or to run a harmful command.")
        )

    val networkHarm = network match
      case Reach.Listed => Vector.empty

      case Reach.Open =>
        Vector(
          Help("It sends the project's files and secrets (for example, .env files and keys) to the server of an attacker."),
          Help("It sends the agent's login to an attacker, who then uses your account."),
          Help("It downloads a program from the internet and runs it in the sandbox (for example, a crypto miner).")
        )

    val systemHarm = system match
      case SystemView.Hidden => Vector.empty

      case SystemView.Shown =>
        Vector(
          Help("It reads secrets in the journal or in the command lines of processes. They go to its vendor's API."),
          Help("It suspends the machine (only with `programs.agent-sandbox.allowSuspend`).")
        )

    val sshHarm = Option.when(ssh.nonEmpty)(
      Vector(
        Help(show"It runs any command on ${ssh.map(_.name).mkString(", ")}, as the user of the mode's key. It deletes or changes the data there."),
        Help("It sends the project's files to any server that the host reaches (for example, `ssh <host> curl ...`).")
      )
    ).toVector.flatten

    // With the open network, the agent sends data anywhere already.
    val nixHarm = Option.when(nix == NixBuild.Daemon && network == Reach.Listed)(
      Help("It sends the project's files and secrets to the server of an attacker through a Nix build: the build downloads a URL with the data in it.")
    ).toVector

    Summary(
      danger,
      filesHelp,
      Help(reach + more.getOrElse("") + hosts.getOrElse("") + daemon.getOrElse("")),
      systemHelp,
      use,
      filesHarm ++ networkHarm ++ systemHarm ++ sshHarm ++ nixHarm
    )

/** A path, or a short text in place of one ("the project"), that a mode gives. */
object Place extends TextNewtype
type Place = Place.Type

/** A domain that nono's proxy lets through: `api.anthropic.com`. */
object ProxyDomain extends TextNewtype
type ProxyDomain = ProxyDomain.Type

/** A TCP server that the agent reaches: `<host>:<port>`. */
object TcpServer extends TextNewtype
type TcpServer = TcpServer.Type

final case class Endpoint(method: HttpMethodName, path: PathPattern) derives upickle.default.Reader

final case class DomainAccess(domain: ProxyDomain, endpoints: Vector[Endpoint]) derives upickle.default.Reader

/** A command that runs outside the sandbox (nix/module/host-commands.nix).
  *
  * @param verbs
  *   The first arguments that the agent can give (systemctl's `status`). None: the
  *   rule allows other first arguments.
  */
final case class HostCommandAccess(name: CommandName, verbs: Option[Vector[CliWord]]) derives upickle.default.Reader

/** What the sandbox of a mode gives the agent (`accessOf` in sandbox.nix).
  *
  * @param hidden
  *   The paths that show as empty (on macOS, that the agent cannot read).
  * @param domains
  *   The domains that the proxy lets through. None: all domains.
  * @param other
  *   The other ways out of the sandbox: the Nix daemon, the login pages, forwarded
  *   ports.
  */
final case class SandboxAccess(
    readWrite: Vector[Place],
    readOnly: Vector[Place],
    hidden: Vector[Place],
    domains: Option[Vector[DomainAccess]],
    tcp: Vector[TcpServer],
    hostCommands: Vector[HostCommandAccess],
    other: Vector[Place]
) derives upickle.default.Reader

/** A mode with the sandbox (modes.nix): the command that starts the agent in it.
  *
  * @param use
  *   when to use the mode, for `--help`.
  * @param access
  *   what its sandbox gives the agent, for `--details`.
  */
final case class SandboxedMode(
    name: ModeName,
    use: Help,
    program: os.Path,
    capabilities: Capabilities,
    access: SandboxAccess
) derives upickle.default.Reader:
  def summary: Summary = capabilities.summary(use)

/** Why an agent does not have a mode. It continues "<agent> does not have the mode
  * <mode>: ", and ends with a period.
  */
object OffReason extends TextNewtype
type OffReason = OffReason.Type

/** The mode without the sandbox. */
enum Unsandboxed derives upickle.default.Reader:
  /** The agent has it: `program` starts the agent after the user types CONFIRM. */
  case On(program: os.Path)

  /** The agent does not have it (agy, or `programs.agent-sandbox.allowUnsandboxed =
    * false`).
    */
  case Off(reason: OffReason)

object Unsandboxed:
  val summary: Summary =
    Summary(
      Danger.Critical,
      Help("all of your files, read-write, also the credentials."),
      Help("all of the network, with your credentials (git push, gh, the clouds)."),
      Help("all that you can do, without sudo. It starts only after you type CONFIRM."),
      Help("only when no other mode can do the work."),
      Vector(
        Help("It deletes all of your files (`rm -rf ~`)."),
        Help("It sends your ssh keys, cloud credentials and browser logins to the server of an attacker."),
        Help("It pushes harmful code with your git and gh credentials, or installs a program that starts each time you log in.")
      )
    )

/** The settings nix/module/sandbox.nix writes.
  *
  * @param name
  *   The agent's command (`claude`).
  * @param modes
  *   The modes of this agent with the sandbox.
  */
final case class Config(name: CommandName, modes: Vector[SandboxedMode], unsandboxed: Unsandboxed)
    derives upickle.default.Reader:

  /** The modes in the order of `--help`: `sandbox` first, then from the least danger. */
  def ordered: Vector[SandboxedMode] =
    modes.sortBy(_.name.unwrap).sortBy(_.summary.danger.ordinal).sortBy(_.name != ModeName.sandbox)

  /** The names that the user can give: also `unsandboxed`, when it is off. Then the
    * error tells why.
    */
  def names: Vector[ModeName] = ordered.map(_.name) :+ ModeName.unsandboxed

  /** Why the agent does not have `mode`: "<agent> does not have the mode <mode>: ...". */
  def whyOff(mode: ModeName): Message = unsandboxed match
    case Unsandboxed.Off(reason) if mode == ModeName.unsandboxed => msg"$name does not have the mode $mode: $reason"
    case _ => msg"$name does not have the mode $mode."

  /** The mode `mode` with the sandbox. */
  def sandboxed(mode: ModeName): ScriptT[SandboxedMode] =
    modes.find(_.name == mode).toRight(whyOff(mode)).orFail

/** What agent-mode does. */
enum Action:
  /** Start the agent in `mode`, with extra `--ro`/`--rw` directories and `agentArgs`. */
  case Start(mode: ModeName, readOnly: Vector[DirInput], readWrite: Vector[DirInput], agentArgs: CliArgs)

  /** Show the exact access of `mode`. None: of all modes. */
  case Details(mode: Option[ModeName])

final case class Args(action: Action)

object Main:
  val name: CommandName = CommandName("agent-mode")

  /** The modes of the settings. Without them, none: then the command fails anyway. */
  def modeChoice(config: Option[Config]): Choice[ModeName] =
    Choice.named(Noun("mode"), config.toVector.flatMap(_.names))

  /** A label of a mode's line in `--help`, with its emoji, in one width. */
  def label(emoji: Help, name: Help): Styled = show"$emoji ${name.unwrap.padTo(9, ' ')}".styled(Style.Cyan)

  /** The start of the lines under the first line of a label's text: as wide as the
    * indent and the label.
    */
  private val continued = " " * 18

  /** A mode's part of `--help`: its name and danger, then a line for each part of its
    * `summary`.
    *
    * @param off
    *   Why the agent does not have the mode. None: it has the mode.
    */
  def helpOf(m: ModeName, s: Summary, off: Option[Message]): Help =
    val d = s.danger
    val harm = s.harm.map(h => show"- $h").mkString(show"\n$continued")
    val offLine = off.fold("")(why => show"\n     ${label(Help("⛔"), Help("Off:"))} ${why.show.styled(Style.Red)}")
    Help(show"""  ${d.emoji} ${m.show.padTo(13, ' ').styled(Style.Bold)} ${show"danger: $d".styled(d.styles*)}
          |     ${label(Help("📁"), Help("Files:"))} ${s.files}
          |     ${label(Help("🌐"), Help("Network:"))} ${s.network}
          |     ${label(Help("🔧"), Help("System:"))} ${s.system}
          |     ${label(Help("💡"), Help("When:"))} ${s.use}
          |     ${label(Help("💣"), Help("Harm:"))} $harm""".stripMargin + offLine)

  /** The help of each mode of `config`, and of the mode without the sandbox. */
  def modesHelp(config: Config): Help =
    val unsandboxedOff = config.unsandboxed match
      case Unsandboxed.On(_)  => None
      case Unsandboxed.Off(_) => Some(config.whyOff(ModeName.unsandboxed))
    val all = config.ordered.map(m => helpOf(m.name, m.summary, None)) :+
      helpOf(ModeName.unsandboxed, Unsandboxed.summary, unsandboxedOff)
    Help(all.map(_.unwrap).mkString("\n\n"))

  /** The help. With the settings, it names the agent's command and shows its modes.
    * Without them, it names the command `<agent>`, and has no modes: they come from
    * the settings.
    */
  def help(config: Option[Config]): Help =
    val agent = config.fold("<agent>")(_.name.show)
    val modes = config.fold(Help(show"The settings have the modes. `$agent-mode --help` shows them."))(modesHelp)
    Help(
    show"""Start a coding agent in a mode. The agent's command alone (`$agent`) starts it in the sandbox mode.
          |
          |The danger tells how much harm the agent can do when a prompt injection controls it. A prompt injection can come in a web page, an issue, a file or a dependency.
          |
          |${"Modes:".styled(Style.Bold)}
          |
          |$modes
          |
          |Give `--ro <dir>` or `--rw <dir>` before `--` to add read-only or read-write access to an extra directory for this session. Give the agent's own arguments after `--`, for example `$agent-mode home -- --help`. `--details` shows the exact paths, domains and commands of each mode. See docs/agent-sandbox.md.""".stripMargin
  )

  /** The command line, with the modes of the settings (None: without settings). */
  def commandFor(config: Option[Config]): Command[Args] =
    val mode = modeChoice(config)
    val roOpts = Opts.options[String]("ro", "Give this session read-only access to a directory.", metavar = "dir").orEmpty.map(_.toVector.map(DirInput(_)))
    val rwOpts = Opts.options[String]("rw", "Give this session read-write access to a directory.", metavar = "dir").orEmpty.map(_.toVector.map(DirInput(_)))
    val start = (
      Opts.argument[ModeName]()(using mode.argument),
      roOpts,
      rwOpts,
      Opts.arguments[String]("agent-arg").map(a => CliArgs(a.toList)).withDefault(CliArgs(Nil))
    ).mapN(Action.Start.apply)
    val details = (
      Opts.flag("details", "Show the exact access of the mode (of all modes, without a mode).").void,
      Opts.argument[ModeName]()(using mode.argument).orNone
    ).mapN((_, m) => Action.Details(m))
    Command(name.unwrap, help(config).unwrap)((details orElse start).map(Args.apply))

  /** The command line, for `--help` without settings. */
  val command: Command[Args] = commandFor(None)

  /** The command line for completion, with the modes of the settings. */
  def spec(config: Option[Config]): CliSpec[Args] = CliSpec(commandFor(config), modeChoice(config).choices)

  val readConfig: os.Path => ScriptT[Config] = Service.readUserConfig[Config]

  /** A titled list, one entry on each line. Nothing for an empty list. */
  def section[A: cats.Show](title: Noun, entries: Vector[A]): Vector[Help] =
    if entries.isEmpty then Vector.empty else Vector(Help(show"  $title:")) ++ entries.map(e => Help(show"    $e"))

  /** The exact access of a mode with the sandbox, for `--details`. */
  def detailsOf(m: SandboxedMode): Help =
    val a = m.access
    val title = Help(show"${m.name} (danger: ${m.summary.danger})")
    val network = a.domains match
      case None => Vector(Help("all domains"))

      case Some(domains) =>
        domains.map(d =>
          Help(show"${d.domain}: ${d.endpoints.map(e => show"${e.method} ${e.path}").mkString(", ")}")
        )

    val commands =
      a.hostCommands.map(c => Help(c.verbs.fold(c.name.show)(v => show"${c.name}: ${v.mkString(", ")}")))
    val body =
      section(Noun("Read-write"), a.readWrite) ++
        section(Noun("Read-only"), a.readOnly) ++
        section(Noun("Hidden (empty)"), a.hidden) ++
        section(Noun("Network, through nono's proxy (HTTP and HTTPS only)"), network) ++
        section(Noun("TCP servers"), a.tcp) ++
        section(Noun("Commands that run outside the sandbox, as you"), commands) ++
        section(Noun("Other ways out of the sandbox"), a.other)
    Help((Vector(title) ++ body).map(_.unwrap).mkString("\n"))

  /** The exact access of the mode without the sandbox, for `--details`. */
  val unsandboxedDetails: Help = Help(
    show"""${ModeName.unsandboxed} (danger: ${Unsandboxed.summary.danger})
          |  No sandbox: all of your files, all of the network, and all that you can do without sudo.""".stripMargin
  )

  /** The details of `mode`. None: of all modes that the agent has. */
  def details(config: Config, mode: Option[ModeName]): ScriptT[Vector[Help]] = (mode, config.unsandboxed) match
    case (None, Unsandboxed.On(_)) => (config.ordered.map(detailsOf) :+ unsandboxedDetails).pure[ScriptT]
    case (None, Unsandboxed.Off(_)) => config.ordered.map(detailsOf).pure[ScriptT]
    case (Some(ModeName.unsandboxed), Unsandboxed.On(_)) => Vector(unsandboxedDetails).pure[ScriptT]
    case (Some(m), _) => config.sandboxed(m).map(s => Vector(detailsOf(s)))

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val WithSettings(config, args) = Service.parseWithSettings(readConfig, commandFor, cliArgs).await
    args.action match
      case Action.Start(m, ro, rw, agentArgs) =>
        val hasExtra = ro.nonEmpty || rw.nonEmpty
        val env =
          if !hasExtra then Env.empty
          else
            val home = IO(os.home).liftToScript.await
            val cwd = IO(os.pwd).liftToScript.await
            val modeConfig = (m, config.unsandboxed) match
              case (ModeName.unsandboxed, Unsandboxed.On(_)) =>
                fail[SandboxedMode](msg"--ro and --rw cannot be used with unsandboxed mode.").await

              case _ =>
                val s = config.sandboxed(m).await
                failUnless(s.capabilities.files != Files.Home)(
                  msg"--ro and --rw cannot be used with mode $m because it reads your home."
                ).await
                s
            val _ = modeConfig
            val resolveAll = (inputs: Vector[DirInput], access: DirAccess) =>
              inputs.traverse(raw => DirPolicy.resolveCliPath(raw, home, cwd).orFail.map(p => ExtraDir(p, access)))
            val roDirs = resolveAll(ro, DirAccess.ReadOnly).await
            val rwDirs = resolveAll(rw, DirAccess.ReadWrite).await
            val extra = roDirs ++ rwDirs
            Env(Map(DirPolicy.extraDirsEnvVar.unwrap -> upickle.default.write(extra)))
        val program = (m, config.unsandboxed) match
          case (ModeName.unsandboxed, Unsandboxed.On(p)) => p.pure[ScriptT]
          case _ => config.sandboxed(m).map(_.program)
        Proc.exec(CommandWords(Vector(program.await.toString) ++ agentArgs.unwrap), env = env).await

      case Action.Details(only) =>
        val shown = details(config, only).await
        Output.plain.println(shown.map(_.unwrap).mkString("\n\n")).liftToScript.await
        ExitCode.Success
  }
