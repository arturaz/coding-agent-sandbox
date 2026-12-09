// agent-unsandboxed (nix/module/sandbox.nix): runs a coding agent without the
// sandbox, as the user, from its own install (`unsandboxedPrefix`). In `Ask` mode
// (`<agent>-mode unsandboxed`), it shows the risks and any unsafe fields of the
// project's settings (`safeProjectSettings`), and starts the agent only when the user
// types CONFIRM on a terminal. In `External` mode (`externallySandboxed` on a profile),
// an outside sandbox already contains the agent, so it writes one line to stderr and
// starts the agent without a question. The agent's install is not the sandbox's: a
// sandboxed agent could change that one, and thus run code here. See
// docs/agent-sandbox.md.
package agentsandbox.unsandboxed

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.Command
import agentsandbox.lib.*
import agentsandbox.lib.given

/** A JSON file of a project that the agent reads as settings (the agent's
  * `safeProjectSettings` in nix/module/default.nix).
  *
  * @param path
  *   The path relative to the root of the project.
  * @param safe
  *   The fields that cannot run a command, load code, or let the agent do more without
  *   a question. The other fields show.
  */
final case class SettingsFile(path: os.RelPath, safe: JsonAllowed) derives upickle.default.Reader

/** Whether `agent-unsandboxed` asks for confirmation before it starts the agent. */
enum Confirmation derives upickle.default.Reader:
  /** Show the risks and unsafe project settings, and start only after the user types
    * `CONFIRM` on a terminal.
    */
  case Ask

  /** Write one line to stderr and start without a question: an outside sandbox already
    * contains the agent (`externallySandboxed` in `programs.agent-sandbox.profiles`).
    */
  case External

/** The settings nix/module/sandbox.nix writes.
  *
  * @param name
  *   The agent's command (`claude`, or `claude-work`). The text shows it.
  * @param program
  *   The agent's command without the sandbox (nix/lib/self-updating.nix, with its own
  *   install).
  * @param env
  *   Environment variables for the agent (for example, `CLAUDE_CONFIG_DIR` for a
  *   profile). Empty when the agent has no profile.
  * @param settingsFiles
  *   The project settings files to check before the question in `Ask` mode.
  * @param confirmation
  *   Whether to ask for `CONFIRM` (`Ask`) or start directly because an outside sandbox
  *   contains the agent (`External`).
  * @param resume
  *   How to print a resume command after interactive exit. None: do not print one.
  * @param args
  *   The arguments before the user's arguments (for example, a profile's `instructions`
  *   after the agent's `systemPromptFlag`). Empty: none.
  */
final case class Config(
    name: CommandName,
    program: os.Path,
    env: Env,
    settingsFiles: Vector[SettingsFile],
    confirmation: Confirmation,
    resume: Option[ResumeSpec],
    args: Vector[CliWord]
) derives upickle.default.Reader

object Main:
  val name: CommandName = CommandName("agent-unsandboxed")

  /** What the user types to start the agent. */
  val confirmation = "CONFIRM"

  val command: Command[CliArgs] =
    Service.argsCommand(
      name,
      Help(show"Run a coding agent without agent-sandbox (after $confirmation, or directly when an outside sandbox contains it).")
    )

  /** The risks, and the question. On a terminal, with colors and emojis. */
  def warning(agent: CommandName): String =
    def bold(text: String) = text.styledError(Style.Bold)
    show"""
      |${show"🚨 WARNING: this starts $agent WITHOUT THE SANDBOX. 🚨".styledError(Style.Bold, Style.Red)}
      |
      |${bold("The agent can do all that you can do:")}
      |📁 ${bold("Files:")} read and change all of your files: ssh keys, the logins of your
      |   tools, your browser profiles, all of your projects.
      |🔑 ${bold("Credentials:")} push and publish with your credentials (git, gh, npm,
      |   the clouds).
      |🌐 ${bold("Network:")} connect to all of the network, and send your files to any
      |   server.
      |🔧 ${bold("System:")} start programs outside of all sandboxes (D-Bus, the display,
      |   the ssh agent).
      |
      |💣 ${"A prompt injection in a web page, an issue, a file or a dependency can tell".styledError(Style.Yellow)}
      |   ${"the agent to do these things.".styledError(Style.Yellow)} ${"Nothing stops it.".styledError(Style.Bold, Style.Red)}
      |
      |💡 ${show"Use $agent, or another mode of $agent-mode (see $agent-mode --help), when".styledError(Style.Green)}
      |   ${"you can.".styledError(Style.Green)}
      |
      |👉 Type ${confirmation.styledError(Style.Bold, Style.Cyan)} to start it. Any other text stops it: """.stripMargin

  /** The lines that show the fields of `files` in `project` that are set and are not
    * safe: one line for each part of a field (`Json.leavesExcept`), `<file>: <path> =
    * <value>`. A field that is not known shows too. A file that is not a JSON object
    * gives a line that says so.
    */
  def unsafeSettings(project: os.Path, files: Vector[SettingsFile]): IO[Vector[String]] =
    files.flatTraverse(file =>
      Files.readIfExists(project / file.path).map {
        case None => Vector.empty

        case Some(text) =>
          Json.read(text) match
            case None => Vector(show"${file.path}: not JSON. Examine it before you continue.")

            case Some(json) if json.objOpt.isEmpty =>
              Vector(show"${file.path}: not a JSON object. Examine it before you continue.")

            case Some(json) =>
              Json.leavesExcept(json, file.safe, JsonPath("")).map(leaf => show"${file.path}: ${leaf.line}")
      }
    )

  /** Resolves symlinked entries in `PATH` (for example `~/.nix-profile/bin` into
    * `/nix/store/.../bin`) so an outside sandbox that hides symlink intermediates (such
    * as `~/.local/state/nix/profiles`) still finds the user's tools.
    */
  private def resolvedPathEnv(env: Env): IO[Env] =
    env.pathEnv.flatMap {
      case None       => IO.pure(env)
      case Some(path) => path.resolve.map(env.withPath)
    }

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[Config](file).await
    val prefix = SessionResume.takePrefix(config.name).liftToScript.await
    val interactive = SessionResume.isInteractive.liftToScript.await

    val execEnv = config.confirmation match
      case Confirmation.Ask =>
        failUnless(Terminal.stdinIsTerminal.liftToScript.await)(
          msg"A person must type $confirmation on a terminal. The input is not a terminal."
        ).await
        val cwd = IO(os.pwd).await
        val project = VcsRoot.of(cwd).await.getOrElse(cwd)
        val unsafe = unsafeSettings(project, config.settingsFiles).liftToScript.await

        val unsafeText =
          if unsafe.isEmpty then ""
          else
            show"\n${show"⚠️  The settings of $project have these fields, which can run commands here. An agent in the sandbox can change them:".styledError(Style.Bold, Style.Yellow)}\n" +
              unsafe.map(line => show"   $line\n").mkString
        Output.plain.error(unsafeText + warning(config.name)).liftToScript.await
        val answer = IO.blocking(Option(scala.io.StdIn.readLine()).getOrElse("")).liftToScript.await
        failUnless(answer.trim == confirmation)(msg"You did not type $confirmation. ${config.name} did not start.").await
        config.env

      case Confirmation.External =>
        Output.plain
          .errorln(
            show"${config.name} starts without agent-sandbox: an outside sandbox contains it (programs.agent-sandbox.profiles)."
          )
          .liftToScript
          .await
        resolvedPathEnv(config.env).liftToScript.await

    val commandWords = Vector(config.program.toString) ++ config.args.map(_.unwrap) ++ args.unwrap
    (config.resume, interactive) match
      case (Some(resumeSpec), true) =>
        SessionResume.tempSessionFile
          .use { sessionFile =>
            async[IO] {
              val resumeEnv = sessionFile.fold(Map.empty[String, String])(f =>
                Map(SandboxEnvVar.SessionFile.name -> f.inside.toString)
              )
              val status = Proc
                .foreground(os.proc(commandWords), os.pwd, env = Env(execEnv.unwrap ++ resumeEnv))
                .await
              sessionFile.traverse_(sf => SessionResume.printResume(prefix, resumeSpec, sf.host)).await
              status.toExitCode
            }
          }
          .liftToScript
          .await

      case _ =>
        Proc.exec(CommandWords(commandWords), env = execEnv).await
  }
