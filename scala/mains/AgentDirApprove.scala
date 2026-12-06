// agent-dir-approve (nix/module/approvals.nix): asks the user whether a coding agent
// in the sandbox can access a directory outside the project (read-only or read-write).
// The inside command `agent-request-dir` sends `<ro|rw>\0<dir>\0` over a session
// socket. Because kernel sandboxes cannot mount new paths into a running process, an
// approved grant is saved outside the sandbox and applied when the next session starts.
// See docs/agent-sandbox.md.
package agentsandbox.dir_approve

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The settings nix/module/sandbox.nix writes. A path in them can start with `~`
  * (`Service.parseUserConfig`).
  *
  * @param name
  *   The command of the sandbox (`claude`, `agent-shell`), for the dialog.
  * @param instance
  *   The agent and profile (`claude`, `claude-work`, `agent-shell`): the rules and
  *   saved answers belong to it.
  * @param dialog
  *   The program that asks the user. Its arguments: the seconds that it waits, the
  *   title, the text. It prints a word of `DirDialogAnswer`. Anything else denies.
  * @param timeout
  *   How long the dialog waits for the user.
  * @param rules
  *   The directory rules of the Nix settings (`approvals.dirs.rules`).
  * @param saved
  *   The file with permanent directory rules from dialog answers (`DirRule`).
  * @param onceDir
  *   The directory with per-project one-shot grants (`allow-once`).
  * @param homeHidden
  *   Hidden credential and history paths in the user's home.
  * @param protectedDirs
  *   Sandbox internal directories that must never be exposed.
  * @param readOnlyDirs
  *   Paths of the user's home mounted read-only by default.
  */
final case class Config(
    name: CommandName,
    instance: CommandName,
    dialog: os.Path,
    timeout: Seconds,
    rules: Vector[DirRule],
    saved: os.Path,
    onceDir: os.Path,
    homeHidden: Vector[os.Path],
    protectedDirs: Vector[os.Path],
    readOnlyDirs: Vector[os.Path],
    platform: HostPlatform
) derives upickle.default.Reader

/** A parsed directory access request from inside the sandbox. */
final case class DirRequest(access: DirAccess, rawPath: DirInput)

/** Whether the session runs with open network access. */
enum NetworkReach:
  case Listed, Open

/** The answer of the directory approval dialog, with the word that the dialog prints. */
enum DirDialogAnswer(val word: String):
  /** Only refuse this request. */
  case Deny extends DirDialogAnswer("deny")

  /** Refuse now and in all later sessions of this agent and profile. */
  case DenyAlways extends DirDialogAnswer("deny-always")

  /** Allow once on the next start in this project. */
  case AllowOnce extends DirDialogAnswer("allow-once")

  /** Allow in all sessions of this project for this agent and profile. */
  case AllowProject extends DirDialogAnswer("allow-project")

  /** Allow in all sessions of all projects for this agent and profile. */
  case AllowAlways extends DirDialogAnswer("allow-always")

/** The exit status and message returned to `agent-request-dir`. */
final case class Reply(status: ExitStatus, message: Message)

object Main:
  val name: CommandName = CommandName("agent-dir-approve")

  val command = Service.configCommand(
    name,
    Help("Ask the user whether a coding agent in the sandbox can access a directory outside the project.")
  )

  private val requestLimit: Int = 65536

  /** Parses `<ro|rw>\0<path>\0` from `bytes`. */
  def parseRequest(bytes: Array[Byte]): Either[Message, DirRequest] =
    val text = String(bytes, "UTF-8")
    if bytes.length > requestLimit then Left(msg"The request is longer than $requestLimit bytes.")
    else if !text.endsWith("\u0000") then Left(msg"The request does not end with a NUL byte.")
    else
      text.dropRight(1).split("\u0000", -1).toVector match
        case Vector(mode, rawPath) =>
          DirAccess
            .ofWord(mode)
            .toRight(msg"The access mode must be ro or rw, not $mode.")
            .map(access => DirRequest(access, DirInput(rawPath)))

        case _ => Left(msg"The request must contain mode and directory path.")

  /** The first word of `dialog`'s output. Unknown words deny. */
  def dialogAnswer(output: Stdout): DirDialogAnswer =
    output.unwrap.linesIterator
      .nextOption()
      .map(_.trim)
      .flatMap(word => DirDialogAnswer.values.find(_.word == word))
      .getOrElse(DirDialogAnswer.Deny)

  /** Builds the title and body shown by `config.dialog`. */
  def dialogText(
      config: Config,
      access: DirAccess,
      target: RealPath,
      project: os.Path,
      network: NetworkReach
  ): DialogText =
    val modeTitle = access match
      case DirAccess.ReadOnly  => "read-only"
      case DirAccess.ReadWrite => "READ-WRITE"
    val modeWarn = access match
      case DirAccess.ReadOnly =>
        "The agent will be able to read files in this directory."
      case DirAccess.ReadWrite =>
        "WARNING: The agent will be able to change and delete files in this directory."
    val netWarn = network match
      case NetworkReach.Listed => ""
      case NetworkReach.Open =>
        " Open-network mode is active: the agent can send any data it reads to any server."
    val choices =
      "\"Allow next session\" grants access once on the next start in this project. " +
        "\"Allow for this project\" saves it for this project. " +
        show"\"Always allow\" and \"Always deny\" apply to all projects of ${config.instance}."
    DialogText(
      DialogTitle(show"${config.name}: $modeTitle ${target.unwrap}"),
      DialogBody(
        show"Directory: ${target.unwrap}\nAccess: ${access.label}\nProject: $project\n$modeWarn$netWarn\n$choices"
      )
    )

  /** Runs `config.dialog` and returns its choice. Failures deny. */
  def ask(
      config: Config,
      access: DirAccess,
      target: RealPath,
      project: os.Path,
      network: NetworkReach
  ): IO[DirDialogAnswer] =
    val shown = dialogText(config, access, target, project, network)
    Proc
      .output(os.proc(config.dialog, config.timeout.unwrap.toString, shown.title.unwrap, shown.body.unwrap), project, stdin = os.Pipe)
      .map((status, out) => if status.isSuccess then dialogAnswer(out) else DirDialogAnswer.Deny)
      .handleError(_ => DirDialogAnswer.Deny)

  /** Evaluates rules and, if undecided, prompts the user and persists the decision. */
  def decide(
      config: Config,
      access: DirAccess,
      verified: VerifiedExtraDir,
      project: os.Path,
      network: NetworkReach
  ): IO[Reply] =
    val lockFile = config.saved / os.up / "dir-approve.lock"
    Files.exclusiveLock(lockFile).use { _ =>
      async[IO] {
        val rules = DirPolicy.loadRules(config.rules, config.saved).await
        val onceFile = config.onceDir / Files.projectId(project)
        val onceGrants = DirPolicy.readOnce(onceFile).await
        DirPolicy.evaluate(rules, verified.path, access, project) match
          case Some(DirRuleAction.Deny) =>
            Reply(ExitStatus(1), msg"Access to ${verified.path} is denied by an existing rule.")

          case Some(DirRuleAction.Allow(_)) =>
            Reply(
              ExitStatus.success,
              msg"Access to ${verified.path} (${access.label}) is already allowed by your rules. Restart the session (for example, with --resume) if it is not mounted yet."
            )

          case None if onceGrants.exists(g => verified.path.unwrap.startsWith(g.path) && g.access.satisfies(access)) =>
            Reply(
              ExitStatus.success,
              msg"Access to ${verified.path} (${access.label}) is already approved for the next session. Restart the session (for example, with --resume) to use it."
            )

          case None =>
            ask(config, access, verified.path, project, network).await match
              case DirDialogAnswer.Deny =>
                Reply(ExitStatus(1), msg"The user denied ${access.label} access to ${verified.path}.")

              case DirDialogAnswer.DenyAlways =>
                val rule = DirRule(DirRuleAction.Deny, verified.path.unwrap, DirScope.AllProjects)
                val saved = DirPolicy.saveRule(config.saved, rule).await
                Reply(
                  ExitStatus(1),
                  saved.getOrElse(msg"The user always denies access to ${verified.path}.")
                )

              case DirDialogAnswer.AllowOnce =>
                val saved = DirPolicy.saveOnce(onceFile, ExtraDir(verified.path.unwrap, access)).await
                saved match
                  case Some(err) => Reply(ExitStatus(1), err)
                  case None =>
                    Reply(
                      ExitStatus.success,
                      msg"Approved ${access.label} access to ${verified.path} for the next session in this project. Restart the session (for example, with --resume) to use it."
                    )

              case DirDialogAnswer.AllowProject =>
                val rule = DirRule(DirRuleAction.Allow(access), verified.path.unwrap, DirScope.Project(project))
                val saved = DirPolicy.saveRule(config.saved, rule).await
                saved match
                  case Some(err) => Reply(ExitStatus(1), err)
                  case None =>
                    Reply(
                      ExitStatus.success,
                      msg"Approved ${access.label} access to ${verified.path} for this project. Restart the session (for example, with --resume) to use it."
                    )

              case DirDialogAnswer.AllowAlways =>
                val rule = DirRule(DirRuleAction.Allow(access), verified.path.unwrap, DirScope.AllProjects)
                val saved = DirPolicy.saveRule(config.saved, rule).await
                saved match
                  case Some(err) => Reply(ExitStatus(1), err)
                  case None =>
                    Reply(
                      ExitStatus.success,
                      msg"Approved ${access.label} access to ${verified.path} for all projects of ${config.instance}. Restart the session (for example, with --resume) to use it."
                    )
      }
    }

  /** Renders `reply` as `<status>\n<message>\n`. */
  def render(reply: Reply): String =
    show"${reply.status}\n${reply.message}\n"

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    val home = IO(os.home).liftToScript.await
    val bytes = IO.blocking(System.in.readNBytes(requestLimit + 1)).liftToScript.await
    val env = IO(sys.env).liftToScript.await
    val projectOpt = env.get(DirPolicy.projectEnvVar.unwrap).filter(_.startsWith("/")).map(os.Path(_))
    val network =
      if env.get(DirPolicy.openNetworkEnvVar.unwrap).contains("1") then NetworkReach.Open else NetworkReach.Listed
    val darwinTmp = env.get("TMPDIR").filter(_.startsWith("/")).map(os.Path(_))
    val protection = DirProtection(home, config.homeHidden, config.protectedDirs, config.readOnlyDirs, config.platform, darwinTmp)

    val reply = (parseRequest(bytes), projectOpt) match
      case (Left(err), _) => Reply(ExitStatus(1), err)

      case (_, None) => Reply(ExitStatus(1), msg"${DirPolicy.projectEnvVar} is not set.")

      case (Right(req), Some(project)) =>
        DirPolicy.expandUserPath(req.rawPath, home) match
          case Left(err) => Reply(ExitStatus(1), err)

          case Right(expanded) =>
            DirPolicy.validate(expanded, req.access, Some(project), protection).liftToScript.await match
              case Left(err)       => Reply(ExitStatus(1), err)
              case Right(verified) => decide(config, req.access, verified, project, network).liftToScript.await

    Output.plain.print(render(reply)).liftToScript.await
    ExitCode.Success
  }
