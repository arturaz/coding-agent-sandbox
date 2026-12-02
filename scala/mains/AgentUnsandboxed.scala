// agent-unsandboxed (nix/module/sandbox.nix): runs a coding agent without the
// sandbox, as the user, with all of the user's files, network and programs (the
// unsandboxed mode of agent-mode, with `programs.agent-sandbox.allowUnsandboxed`). It first shows
// the risks, and starts the agent only when the user types CONFIRM on a terminal. The
// agent's install is not the sandbox's: a sandboxed agent could change that one, and
// thus run code here. Before the question, it shows each field of the project's
// settings that is not known to be safe (`safeProjectSettings`): an agent in the
// sandbox could have put a command there. See docs/agent-sandbox.md.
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

/** The settings nix/module/sandbox.nix writes.
  *
  * @param name
  *   The agent's command in the sandbox (`claude`). The text shows it.
  * @param program
  *   The agent's command without the sandbox (nix/lib/self-updating.nix, with its own
  *   install).
  * @param env
  *   Environment variables for the agent (for example, `CLAUDE_CONFIG_DIR` for a
  *   profile). Empty when the agent has no profile.
  */
final case class Config(name: CommandName, program: os.Path, env: Env, settingsFiles: Vector[SettingsFile])
    derives upickle.default.Reader

object Main:
  val name: CommandName = CommandName("agent-unsandboxed")

  /** What the user types to start the agent. */
  val confirmation = "CONFIRM"

  val command: Command[CliArgs] =
    Service.argsCommand(name, Help(show"Run a coding agent without the sandbox, after the user types $confirmation."))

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

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[Config](file).await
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
    Proc.exec(CommandWords(Vector(config.program.toString) ++ args.unwrap), env = config.env).await
  }
