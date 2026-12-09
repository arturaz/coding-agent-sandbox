// agent-mode (nix/module/sandbox.nix): starts a coding agent in one of its
// modes (the `<agent>-mode` commands). `<agent>` alone starts the agent in the sandbox
// (the sandbox mode). Each flag (`FlagHelp`: `--nix`, `--open`, ...) sets an option of
// the mode. The flags choose a variant of it. Each mode is a command of its own that
// sandbox.nix makes (agent-sandbox, or agent-unsandboxed), and the command gets the
// flags in `AGENT_SANDBOX_FLAGS` (`ModeFlagsEnv`). Its `--help` tells the
// danger of each mode, what it can reach, examples of the harm it can do, when to use
// it, and the flags that it takes. For a mode or a flag that the agent does not have,
// the help and the error tell why. `--details` shows the exact access of each mode,
// from the settings of its sandbox. See docs/agent-sandbox.md.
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

/** The network that the agent reaches in a mode (`network` in modes.nix). */
enum Reach derives upickle.default.Reader:
  /** Only the listed domains. */
  case Listed

  /** Only the agent's API. */
  case Api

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
    files: ModeFiles,
    network: Reach,
    system: SystemView,
    nix: NixBuild,
    domains: Vector[ProxyDomain],
    ssh: Vector[SshHost]
) derives upickle.default.Reader:

  def danger: Danger =
    val sendsAnywhere = network match
      case Reach.Open                => true
      case Reach.Listed | Reach.Api => false
    val daemon = nix match
      case NixBuild.Daemon => true
      case NixBuild.Off    => false
    val readsHome = files match
      case ModeFiles.Home                              => true
      case ModeFiles.Project | ModeFiles.ProjectReadOnly => false
    if sendsAnywhere || ssh.nonEmpty || daemon then Danger.High
    else if readsHome then Danger.Medium
    else Danger.Low

  def summary(use: Help): Summary =
    val filesHelp = files match
      case ModeFiles.Project => Help("the project (read-write), the agents' own home. Not your other files.")
      case ModeFiles.ProjectReadOnly =>
        Help("the project (read-only: it changes nothing there), the agents' own home. Not your other files.")
      case ModeFiles.Home => Help("all of your home, read-only, except the credentials (ssh, keyrings, logins, browsers).")

    val reach = (files, network) match
      case (_, Reach.Open)                => "all of the network. It can send the project's files to any server."
      case (ModeFiles.Home, _) | (_, Reach.Api) => "only its API: all that it reads goes to its vendor."
      case (ModeFiles.Project | ModeFiles.ProjectReadOnly, Reach.Listed) =>
        "only the listed domains (by default GitHub and npm read-only, the Nix cache) and its API."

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
      case ModeFiles.Project =>
        Vector(
          Help("It deletes or changes the project's files. Keep a copy outside the sandbox (push the changes)."),
          Help("It puts harmful code into the project (a build script, a test, a dependency). That code runs without the sandbox when you build, test or deploy the project.")
        )

      case ModeFiles.ProjectReadOnly =>
        Vector(
          Help("It gives a wrong answer, because a file in the project has a prompt injection. For example, it tells you that harmful code is safe.")
        )

      case ModeFiles.Home =>
        Vector(
          Help("It sends your private files (documents, mail, the secrets of other projects) to its vendor."),
          Help("It gives a wrong answer, because a file in your home has a prompt injection. For example, it tells you to delete a file that you need, or to run a harmful command.")
        )

    val networkHarm = network match
      case Reach.Listed | Reach.Api => Vector.empty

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

    // With the open network, the agent sends data anywhere already. The rules of
    // modes.nix do not give the daemon with only the API.
    val nixHarm = (nix, network) match
      case (NixBuild.Daemon, Reach.Listed | Reach.Api) =>
        Vector(
          Help("It sends the project's files and secrets to the server of an attacker through a Nix build: the build downloads a URL with the data in it.")
        )

      case (NixBuild.Daemon, Reach.Open) | (NixBuild.Off, _) => Vector.empty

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

/** A TCP server that the agent reaches: `<host>:<port>`. */
object TcpServer extends TextNewtype
type TcpServer = TcpServer.Type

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
    readOnly: PlaceGroups,
    hidden: Vector[Place],
    domains: Option[Vector[DomainAccess]],
    tcp: Vector[TcpServer],
    hostCommands: Vector[HostCommandAccess],
    other: PlaceGroups
) derives upickle.default.Reader

/** Places in groups (`accessOf` in sandbox.nix: each group depends on at most one
  * option of the mode, thus the parts of the settings can hold it), in the order of the
  * names of the groups.
  */
final case class PlaceGroups(places: Vector[Place])

object PlaceGroups:
  given upickle.default.Reader[PlaceGroups] =
    upickle.default.reader[Map[String, Vector[Place]]].map(groups => PlaceGroups(groups.toVector.sortBy(_._1).flatMap(_._2)))

/** What `--help` and `--details` show of a variant of a mode (`detailsOf` in
  * sandbox.nix).
  *
  * @param access
  *   What its sandbox gives the agent, for `--details`.
  */
final case class ModeDetails(capabilities: Capabilities, access: SandboxAccess) derives upickle.default.Reader

/** A mode with the sandbox, as sandbox.nix writes it.
  *
  * @param use
  *   When to use the mode, for `--help`.
  * @param program
  *   The command of the mode. It gets the flags in `AGENT_SANDBOX_FLAGS`.
  * @param details
  *   What `--help` and `--details` show of it, in parts for its flags (`ModeDetails`).
  */
final case class SandboxedMode(name: ModeName, use: Help, program: os.Path, flags: ModeFlags, details: SettingsParts)
    derives upickle.default.Reader:

  /** The mode with the flags `wanted`, or why it does not take them. */
  def variant(wanted: Vector[FlagName]): Either[Message, Variant] =
    flags.variant(wanted).flatMap(v => details.decode[ModeDetails](v).map(Variant(this, v, _)))

/** A variant of a mode with the sandbox, and what it gives. */
final case class Variant(mode: SandboxedMode, variant: ModeVariant, details: ModeDetails):
  def summary: Summary = details.capabilities.summary(mode.use)

/** What a flag does to a mode, for `--help`. */
enum FlagEffect:
  /** The mode has what the flag gives already. */
  case Has

  /** The mode takes the flag: then it has the danger `danger`. */
  case Takes(danger: Danger)

  /** A rule does not allow the mode with the flag. */
  case Refused(reason: RefusalReason)

/** What the flag `flag` does to a mode. */
final case class FlagOfMode(flag: FlagName, effect: FlagEffect)

/** A mode with the sandbox, without flags (`base`), and what each flag does to it. */
final case class ShownMode(base: Variant, flags: Vector[FlagOfMode]):
  def name: ModeName = base.mode.name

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
  * @param flags
  *   The flags of the modes, with their help.
  * @param workers
  *   The workers that `--worker` can give (`programs.agent-sandbox.workers`).
  */
final case class Settings(
    name: CommandName,
    flags: Vector[FlagHelp],
    modes: Vector[SandboxedMode],
    unsandboxed: Unsandboxed,
    workers: Vector[WorkerName]
) derives upickle.default.Reader

/** The settings, with each mode without flags and with each flag.
  *
  * @param name
  *   The agent's command (`claude`).
  * @param flags
  *   The flags of the modes, with their help.
  * @param modes
  *   The modes with the sandbox in the order of `--help`: `sandbox` first, then from the
  *   least danger.
  * @param workers
  *   The workers that `--worker` can give.
  */
final case class Config(
    name: CommandName,
    flags: Vector[FlagHelp],
    modes: Vector[ShownMode],
    unsandboxed: Unsandboxed,
    workers: Vector[WorkerName]
):

  /** The names that the user can give: also `unsandboxed`, when it is off. Then the
    * error tells why.
    */
  def names: Vector[ModeName] = modes.map(_.name) :+ ModeName.unsandboxed

  /** Why the agent does not have `mode`: "<agent> does not have the mode <mode>: ...". */
  def whyOff(mode: ModeName): Message = unsandboxed match
    case Unsandboxed.Off(reason) if mode == ModeName.unsandboxed => msg"$name does not have the mode $mode: $reason"
    case _ => msg"$name does not have the mode $mode."

  /** The variant of the mode `mode` with the sandbox, with the flags `flags`. */
  def variant(mode: ModeName, flags: Vector[FlagName]): ScriptT[Variant] =
    modes.find(_.name == mode).toRight(whyOff(mode)).flatMap(_.base.mode.variant(flags)).orFail

  /** The flags that the mode `m` takes, with the danger of each variant, and the flags
    * that it does not take, with the reason. None: there is no flag that it does not
    * have already.
    */
  def flagsOf(m: ShownMode): Option[Help] =
    val taken = m.flags.flatMap(f =>
      f.effect match
        case FlagEffect.Takes(d)                     => Vector(show"${f.flag.word.show.styled(Style.Bold)} (${show"danger: $d".styled(d.styles*)})")
        case FlagEffect.Has | FlagEffect.Refused(_) => Vector.empty
    )
    val refused = m.flags.flatMap(f =>
      f.effect match
        case FlagEffect.Refused(reason)            => Vector(show"${show"Not ${f.flag.word}:".styled(Style.Red)} $reason")
        case FlagEffect.Has | FlagEffect.Takes(_) => Vector.empty
    )
    val parts = Option.when(taken.nonEmpty)(taken.mkString("", ", ", ".")).toVector ++ refused
    Option.when(parts.nonEmpty)(Help(parts.mkString(" ")))

object Config:

  /** `settings` with each mode without flags and with each flag, or why a part of the
    * settings is wrong.
    */
  def of(settings: Settings): Either[Message, Config] =
    settings.modes
      .traverse(m =>
        for
          base <- m.variant(Vector.empty)
          flags <- m.flags.flags.traverse(f =>
            (f.status match
              case FlagStatus.Has             => Right(FlagEffect.Has)
              case FlagStatus.Refused(reason) => Right(FlagEffect.Refused(reason))
              case FlagStatus.Takes           => m.variant(Vector(f.name)).map(v => FlagEffect.Takes(v.summary.danger))
            ).map(FlagOfMode(f.name, _))
          )
        yield ShownMode(base, flags)
      )
      .map(modes =>
        Config(
          settings.name,
          settings.flags,
          modes.sortBy(_.name.unwrap).sortBy(_.base.summary.danger.ordinal).sortBy(_.name != ModeName.sandbox),
          settings.unsandboxed,
          settings.workers
        )
      )

/** A line of a table in `--help`.
  *
  * @param term
  *   the command or the option, on the left.
  */
final case class HelpRow(term: Help, text: Help)

/** What agent-mode does. */
enum Action:
  /** Start the agent in `mode` with the flags `flags`, with extra `--ro`/`--rw`
    * directories, the hosts of `--ssh-linux`, `--ssh-macos` and `--scp`, and the worker
    * of `--worker` (None: no worker). The agent gets the words after `--`.
    */
  case Start(
      mode: ModeName,
      flags: Vector[FlagName],
      extraDirs: ExtraDirInputs,
      remoteHosts: RemoteHosts,
      worker: Option[WorkerName]
  )

  /** Show the exact access of `mode` with the flags `flags`. None: of all modes without
    * flags, or of the mode `sandbox` with flags.
    */
  case Details(mode: Option[ModeName], flags: Vector[FlagName])

final case class Args(action: Action)

/** What `<agent>-mode` starts.
  *
  * @param program
  *   The command of the mode.
  * @param files
  *   The files that the mode reads. With the home, it takes no `--ro` and `--rw`.
  *   None: the mode without the sandbox.
  * @param variant
  *   The mode with the flags that it adds. The command gets them in
  *   `AGENT_SANDBOX_FLAGS`.
  */
final case class Chosen(program: os.Path, files: Option[ModeFiles], variant: ModeVariant):
  def readsHome: Boolean = files match
    case Some(ModeFiles.Home)                                => true
    case Some(ModeFiles.Project | ModeFiles.ProjectReadOnly) => false
    case None                                                => false

object Main:
  val name: CommandName = CommandName("agent-mode")

  /** The modes of the settings. Without them, none: then the command fails anyway. */
  def modeChoice(config: Option[Config]): Choice[ModeName] =
    Choice.named(Noun("mode"), config.toVector.flatMap(_.names))

  /** The workers of the settings. Without them, none: then `--worker` fails. */
  def workerChoice(config: Option[Config]): Choice[WorkerName] =
    Choice.named(Noun("worker"), config.toVector.flatMap(_.workers))

  /** Why `--worker` does not go with the mode of `files` and `network`. None: it goes.
    * The worker writes the project, and a worker's API gets the project.
    */
  def whyNoWorker(files: ModeFiles, network: Reach): Option[Message] = (files, network) match
    case (ModeFiles.Home, _) => Some(msg"--worker cannot be used with a mode that reads your home: the worker works in a project.")

    case (ModeFiles.ProjectReadOnly, _) =>
      Some(msg"--worker cannot be used with --read-only: the worker changes the project.")

    case (ModeFiles.Project, Reach.Api) =>
      Some(msg"--worker cannot be used with --offline: the worker reaches more than the agent's API.")

    case (ModeFiles.Project, Reach.Listed | Reach.Open) => None

  /** The danger of the sandbox mode with the flag `flag`. None: the sandbox mode does
    * not take the flag.
    */
  def flagDanger(config: Config, flag: FlagName): Option[Danger] =
    config.modes
      .find(_.name == ModeName.sandbox)
      .flatMap(_.flags.find(_.flag == flag))
      .flatMap(f =>
        f.effect match
          case FlagEffect.Takes(d)                     => Some(d)
          case FlagEffect.Has | FlagEffect.Refused(_) => None
      )

  /** A flag's part of `--help`: the flag and its danger, then what it adds.
    *
    * @param danger
    *   The danger of the sandbox mode with the flag. None: not known.
    */
  def flagHelp(f: FlagHelp, danger: Option[Danger]): Help =
    val d = danger.fold("")(d => show"${d.emoji} ${show"danger: $d".styled(d.styles*)} (with the sandbox mode)")
    Help(show"""  ➕ ${f.name.word.show.padTo(13, ' ').styled(Style.Bold)} $d
          |     ${label(Help("🔧"), Help("Gives:"))} ${f.gives}
          |     ${label(Help("📝"), Help("Note:"))} ${f.note}""".stripMargin)

  /** Lines of `--help` with a term on the left (a command, an option) in cyan, and its
    * text on the right, in one column.
    */
  def table(rows: Vector[HelpRow]): Help =
    val width = rows.map(_.term.unwrap.length).maxOption.getOrElse(0)
    Help(rows.map(r => show"  ${r.term.unwrap.padTo(width, ' ').styled(Style.Cyan)}   ${r.text}").mkString("\n"))

  /** A label of a mode's line in `--help`, with its emoji, in one width. */
  def label(emoji: Help, name: Help): Styled = show"$emoji ${name.unwrap.padTo(9, ' ')}".styled(Style.Cyan)

  /** The start of the lines under the first line of a label's text: as wide as the
    * indent and the label.
    */
  private val continued = " " * 18

  /** A mode's part of `--help`: its name and danger, then a line for each part of its
    * `summary`.
    *
    * @param flags
    *   The flags that the mode takes and does not take. None: no line for them.
    * @param off
    *   Why the agent does not have the mode. None: it has the mode.
    */
  def helpOf(m: ModeName, s: Summary, flags: Option[Help], off: Option[Message]): Help =
    val d = s.danger
    val harm = s.harm.map(h => show"- $h").mkString(show"\n$continued")
    val flagsLine = flags.fold("")(f => show"\n     ${label(Help("➕"), Help("Flags:"))} $f")
    val offLine = off.fold("")(why => show"\n     ${label(Help("⛔"), Help("Off:"))} ${why.show.styled(Style.Red)}")
    Help(show"""  ${d.emoji} ${m.show.padTo(13, ' ').styled(Style.Bold)} ${show"danger: $d".styled(d.styles*)}
          |     ${label(Help("📁"), Help("Files:"))} ${s.files}
          |     ${label(Help("🌐"), Help("Network:"))} ${s.network}
          |     ${label(Help("🔧"), Help("System:"))} ${s.system}
          |     ${label(Help("💡"), Help("When:"))} ${s.use}
          |     ${label(Help("💣"), Help("Harm:"))} $harm""".stripMargin + flagsLine + offLine)

  /** The help of each mode of `config`, and of the mode without the sandbox. */
  def modesHelp(config: Config): Help =
    val unsandboxedOff = config.unsandboxed match
      case Unsandboxed.On(_)  => None
      case Unsandboxed.Off(_) => Some(config.whyOff(ModeName.unsandboxed))
    val all = config.modes.map(m => helpOf(m.name, m.base.summary, config.flagsOf(m), None)) :+
      helpOf(ModeName.unsandboxed, Unsandboxed.summary, None, unsandboxedOff)
    Help(all.map(_.unwrap).mkString("\n\n"))

  /** The help. With the settings, it names the agent's command and shows its modes.
    * Without them, it names the command `<agent>`, and has no modes: they come from
    * the settings.
    */
  def help(config: Option[Config]): Help =
    val agent = config.fold("<agent>")(_.name.show)
    val modes = config.fold(Help(show"The settings have the modes. `$agent-mode --help` shows them."))(modesHelp)
    val flags = config.fold("The settings have the flags.")(c =>
      c.flags.map(f => flagHelp(f, flagDanger(c, f.name)).unwrap).mkString("\n\n")
    )
    val examples = table(
      Vector(
        HelpRow(Help(show"$agent-mode --nix"), Help("The sandbox mode with the Nix daemon.")),
        HelpRow(Help(show"$agent-mode --nix --system"), Help("The sandbox mode with the Nix daemon and the commands that show the system.")),
        HelpRow(Help(show"$agent-mode --open"), Help("The sandbox mode with all of the network, for the login.")),
        HelpRow(Help(show"$agent-mode --read-only --offline"), Help("A review of code that you do not trust: the agent changes nothing, and sends data only to its API.")),
        HelpRow(Help(show"$agent-mode home -- --resume"), Help("The home mode. The agent's own arguments come after `--`."))
      )
    )
    val options = table(
      Vector(
        HelpRow(Help("--ro <dir>, --rw <dir>"), Help("Add read-only or read-write access to an extra directory for this session. Give them before `--`.")),
        HelpRow(
          Help("--ssh-linux <host>, --ssh-macos <host>"),
          Help("Let the agent run read-only commands on this host over ssh (`ssh <host> systemctl status <unit>`), with your ssh settings. Other commands ask you first. The agent can also copy files with scp. Not with the home mode or --offline.")
        ),
        HelpRow(
          Help("--scp <host>"),
          Help("Let the agent copy files to and from this host with scp (`scp <file> <host>:<path>`), with your ssh settings. Each copy asks you first. Not with the home mode or --offline.")
        ),
        HelpRow(
          Help("--worker <name>"),
          Help(
            show"🟠 danger: high. Let the agent give prompts to this worker agent (`agent-worker run`), which works in the project outside this sandbox, with its own access (programs.agent-sandbox.workers: ${config.fold("none")(c => if c.workers.isEmpty then "none" else c.workers.mkString(", "))}). Its runs need no question. Not with the home mode, --read-only or --offline."
          )
        ),
        HelpRow(Help("--details [<mode>]"), Help("Show the exact paths, domains and commands of each mode, or of one mode with its flags."))
      )
    )
    Help(
    show"""Start a coding agent in a mode. The agent's command alone (`$agent`) starts it in the sandbox mode. Without a mode, `$agent-mode` starts the sandbox mode too.
          |
          |The danger tells how much harm the agent can do when a prompt injection controls it. A prompt injection can come in a web page, an issue, a file or a dependency.
          |
          |${"Modes:".styled(Style.Bold)}
          |
          |$modes
          |
          |${"Flags:".styled(Style.Bold)} A flag changes one capability of a mode, when the rules of the mode allow it. The line "Flags:" of each mode tells its danger with each flag.
          |
          |$flags
          |
          |${"Examples:".styled(Style.Bold)}
          |
          |$examples
          |
          |${"Other options:".styled(Style.Bold)}
          |
          |$options
          |
          |📖 See docs/agent-sandbox.md.""".stripMargin
  )

  /** The command line, with the modes of the settings (None: without settings). */
  def commandFor(config: Option[Config]): Command[Args] =
    val mode = modeChoice(config)
    // The words after `--` go to the agent (`program`), and decline does not see them.
    // Thus a word such as `--version` after `--` is never a mode.
    val flags = FlagHelp.opts(config.toVector.flatMap(_.flags))
    val start = (
      Opts.argument[ModeName]()(using mode.argument).withDefault(ModeName.sandbox),
      flags,
      DirPolicy.extraDirOpts,
      RemoteSsh.opts,
      Opts
        .option[WorkerName](Worker.flag.unwrap, "Let the agent give prompts to this worker agent (agent-worker).")(using
          workerChoice(config).argument
        )
        .orNone
    ).mapN(Action.Start.apply)
    val details = (
      Opts
        .flag(
          "details",
          "Show the exact access of the mode. Without a mode and flags, of all modes. With flags only, of the sandbox mode."
        )
        .void,
      Opts.argument[ModeName]()(using mode.argument).orNone,
      flags
    ).mapN((_, m, flags) => Action.Details(m, flags))
    Command(name.unwrap, help(config).unwrap)((details orElse start).map(Args.apply))

  /** The command line, for `--help` without settings. */
  val command: Command[Args] = commandFor(None)

  /** The command line for completion, with the modes of the settings. */
  def spec(config: Option[Config]): CliSpec[Args] =
    CliSpec(commandFor(config), modeChoice(config).choices |+| workerChoice(config).choices)

  val readConfig: os.Path => ScriptT[Config] = file =>
    Service.readUserConfig[Settings](file).flatMap(s => Config.of(s).leftMap(why => msg"$file: $why").orFail)

  /** A titled list, one entry on each line. Nothing for an empty list. */
  def section[A: cats.Show](title: Noun, entries: Vector[A]): Vector[Help] =
    if entries.isEmpty then Vector.empty else Vector(Help(show"  $title:")) ++ entries.map(e => Help(show"    $e"))

  /** The exact access of a variant of a mode with the sandbox, for `--details`. */
  def detailsOf(v: Variant, workers: Vector[WorkerName]): Help =
    val a = v.details.access
    val c = v.details.capabilities
    val title = Help(show"${v.variant.name} (danger: ${v.summary.danger})")
    val network = a.domains match
      case None => Vector(Help("all domains"))

      case Some(domains) =>
        domains.map(d =>
          Help(show"${d.domain}: ${d.endpoints.map(e => show"${e.method} ${e.path}").mkString(", ")}")
        )

    val commands =
      a.hostCommands.map(c => Help(c.verbs.fold(c.name.show)(v => show"${c.name}: ${v.mkString(", ")}")))
    val workerLine =
      Option.when(workers.nonEmpty && whyNoWorker(c.files, c.network).isEmpty)(
        Place(
          show"with --worker <name>, a worker agent that works in the project outside the sandbox, with its own access, without a question for each run: ${workers.mkString(", ")} (programs.agent-sandbox.workers)"
        )
      )
    val body =
      section(Noun("Read-write"), a.readWrite) ++
        section(Noun("Read-only"), a.readOnly.places) ++
        section(Noun("Hidden (empty)"), a.hidden) ++
        section(Noun("Network, through nono's proxy (HTTP and HTTPS only)"), network) ++
        section(Noun("TCP servers"), a.tcp) ++
        section(Noun("Commands that run outside the sandbox, as you"), commands) ++
        section(Noun("Other ways out of the sandbox"), a.other.places ++ workerLine)
    Help((Vector(title) ++ body).map(_.unwrap).mkString("\n"))

  /** The exact access of the mode without the sandbox, for `--details`. */
  val unsandboxedDetails: Help = Help(
    show"""${ModeName.unsandboxed} (danger: ${Unsandboxed.summary.danger})
          |  No sandbox: all of your files, all of the network, and all that you can do without sudo.""".stripMargin
  )

  /** The details of `mode` with the flags `flags`. None: of all modes that the agent
    * has, or of the mode `sandbox` with flags.
    */
  def details(config: Config, mode: Option[ModeName], flags: Vector[FlagName]): ScriptT[Vector[Help]] =
    val all = config.modes.map(m => detailsOf(m.base, config.workers))
    (mode, config.unsandboxed) match
      case (None, Unsandboxed.On(_)) if flags.isEmpty  => (all :+ unsandboxedDetails).pure[ScriptT]
      case (None, Unsandboxed.Off(_)) if flags.isEmpty => all.pure[ScriptT]
      case (None, _)                                   => config.variant(ModeName.sandbox, flags).map(v => Vector(detailsOf(v, config.workers)))
      case (Some(ModeName.unsandboxed), Unsandboxed.On(_)) =>
        noFlagsUnsandboxed(flags).as(Vector(unsandboxedDetails))
      case (Some(m), _) => config.variant(m, flags).map(v => Vector(detailsOf(v, config.workers)))

  /** Fails when `flags` are given to the mode without the sandbox: it has all already. */
  def noFlagsUnsandboxed(flags: Vector[FlagName]): ScriptT[Unit] =
    failUnless(flags.isEmpty)(
      msg"${flags.map(_.word).mkString(" ")} cannot be used with unsandboxed mode: it has all already."
    )

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val SplitArgs(own, agentArgs) = CliArgs.split(cliArgs)
    val WithSettings(config, args) = Service.parseWithSettings(readConfig, commandFor, own).await
    args.action match
      case Action.Start(m, flags, extraDirs, remoteHosts, worker) =>
        val chosen = (m, config.unsandboxed) match
          case (ModeName.unsandboxed, Unsandboxed.On(p)) =>
            noFlagsUnsandboxed(flags).await
            failUnless(!extraDirs.nonEmpty)(msg"--ro and --rw cannot be used with unsandboxed mode.").await
            failUnless(remoteHosts.isEmpty)(
              msg"--ssh-linux, --ssh-macos and --scp cannot be used with unsandboxed mode: it has all of ssh already."
            ).await
            failUnless(worker.isEmpty)(
              msg"--worker cannot be used with unsandboxed mode: the agent starts the worker's command itself."
            ).await
            Chosen(p, None, ModeVariant(m, Vector.empty, Vector.empty))

          case _ =>
            val v = config.variant(m, flags).await
            val c = v.details.capabilities
            worker.flatMap(_ => whyNoWorker(c.files, c.network)).traverse_(fail[Unit]).await
            Chosen(v.mode.program, Some(c.files), v.variant)
        failUnless(!extraDirs.nonEmpty || !chosen.readsHome)(
          msg"--ro and --rw cannot be used with mode $m because it reads your home."
        ).await
        val extraEnv =
          if !extraDirs.nonEmpty then Env.empty
          else
            val home = IO(os.home).liftToScript.await
            val cwd = IO(os.pwd).liftToScript.await
            DirPolicy.extraDirsEnv(extraDirs, home, cwd).await
        val resumeEnv =
          SessionResume.prefixEnv(SessionResume.modePrefix(config.name, chosen.variant, extraDirs, remoteHosts, worker))
        val flagsEnv = ModeFlagsEnv.env(chosen.variant.added)
        val env = Env(
          extraEnv.unwrap ++ resumeEnv.unwrap ++ flagsEnv.unwrap ++ RemoteSsh.env(remoteHosts).unwrap ++ Worker.env(worker).unwrap
        )
        Proc.exec(CommandWords(Vector(chosen.program.toString) ++ agentArgs.unwrap), env = env).await

      case Action.Details(only, flags) =>
        failUnless(agentArgs.unwrap.isEmpty)(msg"--details does not take words after --.").await
        val shown = details(config, only, flags).await
        Output.plain.println(shown.map(_.unwrap).mkString("\n\n")).liftToScript.await
        ExitCode.Success
  }
