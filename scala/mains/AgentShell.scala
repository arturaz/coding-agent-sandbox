// agent-shell (nix/module/sandbox.nix): starts an interactive shell inside the exact
// sandbox view of a configured sandboxed agent or profile (`claude`, `agy`, ...),
// without modifying the agent's install, watched state, or one-shot directory grants.
// See docs/agent-sandbox.md.
package agentsandbox.shell

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** A mode of an agent's shell view.
  *
  * @param program
  *   The sandboxed shell wrapper (`agent-sandbox` with `consumeOnce = false`). It gets
  *   the flags in `AGENT_SANDBOX_FLAGS`.
  * @param files
  *   Whether the mode mounts the project or the user's home. A flag does not change
  *   this: `--read-only` keeps the project.
  */
final case class ShellMode(name: ModeName, program: os.Path, files: ModeFiles, flags: ModeFlags)
    derives upickle.default.Reader

/** An agent or profile view that `agent-shell` can enter. */
final case class ShellView(name: CommandName, modes: Vector[ShellMode]) derives upickle.default.Reader

/** The settings nix/module/sandbox.nix writes.
  *
  * @param flags
  *   The flags of the modes, with their help.
  */
final case class Config(views: Vector[ShellView], flags: Vector[FlagHelp]) derives upickle.default.Reader

/** Parsed command-line arguments of `agent-shell`.
  *
  * @param flags
  *   The flags for the mode (`--nix`, `--system`).
  */
final case class Args(
    agent: CommandName,
    mode: ModeName,
    flags: Vector[FlagName],
    extraDirs: ExtraDirInputs,
    remoteHosts: RemoteHosts,
    shellArgs: CliArgs
)

object Main:
  val name: CommandName = CommandName("agent-shell")

  /** The agent/profile names available in the settings. */
  def agentChoice(config: Option[Config]): Choice[CommandName] =
    Choice.named(Noun("agent"), config.toVector.flatMap(_.views.map(_.name)))

  /** The mode names available across views in the settings. */
  def modeChoice(config: Option[Config]): Choice[ModeName] =
    Choice.named(Noun("mode"), config.toVector.flatMap(_.views.flatMap(_.modes.map(_.name))).distinct)

  /** The command line, with the views and modes from the settings (`None`: without settings). */
  def commandFor(config: Option[Config]): Command[Args] =
    val agent = agentChoice(config)
    val mode = modeChoice(config)
    val agentArg = Opts.argument[CommandName]()(using agent.argument)
    val modeOpt = Opts
      .option[ModeName]("mode", "Sandbox mode to enter (default: sandbox).")(using mode.argument)
      .withDefault(ModeName.sandbox)
    val shellArgs = Opts.arguments[String]("shell-arg").map(a => CliArgs(a.toList)).withDefault(CliArgs(Nil))
    val helpText =
      config match
        case None =>
          "Start a shell in the sandbox view of an agent, without consuming one-shot grants."

        case Some(c) =>
          val names = c.views.map(_.name.unwrap).mkString(", ")
          show"""Start a shell in the sandbox view of an agent ($names), without consuming one-shot grants.
                |
                |Give `--ro <dir>` or `--rw <dir>` before `--` to add read-only or read-write access to an extra directory for this shell. Give `--ssh-linux <host>` or `--ssh-macos <host>` to run read-only commands on that host with `ssh <host> <command>`. Give `--scp <host>` to copy files to and from that host with `scp`. Give bash arguments after `--`, for example `agent-shell ${c.views.headOption.map(_.name.unwrap).getOrElse("<agent>")} -- -c 'ls -la'`. See docs/agent-sandbox.md.""".stripMargin
    Command(name.unwrap, helpText)(
      (agentArg, modeOpt, FlagHelp.opts(config.toVector.flatMap(_.flags)), DirPolicy.extraDirOpts, RemoteSsh.opts, shellArgs)
        .mapN(Args.apply)
    )

  /** The command line for completion, with views and modes from the settings. */
  def spec(config: Option[Config]): CliSpec[Args] =
    CliSpec(commandFor(config), agentChoice(config).choices |+| modeChoice(config).choices)

  val readConfig: os.Path => ScriptT[Config] = Service.readUserConfig[Config]

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val WithSettings(config, args) = Service.parseWithSettings(readConfig, commandFor, cliArgs).await

    val view = config.views
      .find(_.name == args.agent)
      .toRight(msg"No sandboxed agent view '${args.agent}' (available: ${config.views.map(_.name.unwrap).mkString(", ")}).")
      .orFail
      .await

    val mode = view.modes
      .find(_.name == args.mode)
      .toRight(msg"${args.agent} does not have mode ${args.mode}.")
      .orFail
      .await
    val variant = mode.flags.variant(args.flags).orFail.await

    val readsHome = mode.files match
      case ModeFiles.Home                                => true
      case ModeFiles.Project | ModeFiles.ProjectReadOnly => false

    failUnless(!args.extraDirs.nonEmpty || !readsHome)(
      msg"--ro and --rw cannot be used with mode ${args.mode} because it reads your home."
    ).await

    val home = IO(os.home).liftToScript.await
    val cwd = IO(os.pwd).liftToScript.await
    val env = DirPolicy.extraDirsEnv(args.extraDirs, home, cwd).await
    val flagsEnv = ModeFlagsEnv.env(variant.added)
    val remoteEnv = RemoteSsh.env(args.remoteHosts)
    Proc
      .exec(
        CommandWords(Vector(mode.program.toString) ++ args.shellArgs.unwrap),
        env = Env(env.unwrap ++ flagsEnv.unwrap ++ remoteEnv.unwrap)
      )
      .await
  }
