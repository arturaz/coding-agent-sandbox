// agent-denials (nix/module/sandbox.nix): shows the network requests of the
// coding agents in the sandbox that nono's proxy refused, from nono's audit of each
// session (`Nono.state` in agent-sandbox). Each line has the time, the command of the
// sandbox (`claude`, `agent-shell-claude`), the project, and nono's reason (the method, the
// path and the domain). `agent-denials clear` hides the refused requests until now
// (`Config.cleared`). Run it outside the sandbox: the agents cannot read the audit.
// See docs/agent-sandbox.md.
package agentsandbox.denials

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import com.monovore.decline.{Command, Opts}
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** nono's ID of a sandbox session: the name of its directory in the audit. */
object NonoSessionId extends TextNewtype
type NonoSessionId = NonoSessionId.Type

/** Why nono's proxy refused a request: "endpoint rules denied POST /v1/sessions: no rule
  * matched on api.anthropic.com:443".
  */
object DenialReason extends TextNewtype
type DenialReason = DenialReason.Type

/** The settings nix/module/sandbox.nix writes.
  *
  * @param state
  *   nono's state directory (its `audit` and `sessions`), outside the sandbox.
  * @param cleared
  *   A file with the time of the last `clear` (milliseconds since 1970). agent-denials
  *   shows only the requests after it. `clear` does not delete nono's audit: the audit
  *   of a running session must stay complete (nono chains the hashes of its events).
  */
final case class Config(state: os.Path, cleared: os.Path) derives upickle.default.Reader

/** What agent-denials does. */
enum Action:
  /** Show the refused requests after the last `clear`. */
  case Show
  /** Hide the refused requests until now. */
  case Clear

object Action:
  given cats.Show[Action] = cats.Show.show(_.toString.toLowerCase)

final case class Args(action: Action)

/** What nono's `sessions/<id>.json` tells about a session.
  *
  * @param name
  *   the command of the sandbox (agent-sandbox gives it to nono's `--name`).
  * @param workdir
  *   the directory where the agent started (in the project).
  */
final case class Session(name: CommandName, workdir: os.Path)

/** A request that nono's proxy refused, in the session `session` (None when nono's
  * file of the session is gone).
  */
final case class Denial(at: java.time.Instant, session: Option[Session], reason: DenialReason)

object Main:
  val name: CommandName = CommandName("agent-denials")

  /** show: the refused requests after the last clear (the default). clear: hide the
    * refused requests until now.
    */
  private val action = Choice.listed(Noun("action"), Action.values.toSeq)

  val command: Command[Args] =
    Command(
      name.unwrap,
      Help(
        "Show the network requests of the coding agents in the sandbox that nono's proxy refused, the oldest first (show), or hide those until now (clear)."
      ).unwrap
    )(
      (
        Opts.argument[Action]()(using action.argument).withDefault(Action.Show)
      ).map(Args.apply)
    )

  val choices: Choices = action.choices

  private val timeFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

  /** The session in the text of nono's `sessions/<id>.json`, if it has a name and a
    * directory.
    */
  def session(text: String): Option[Session] =
    Json.read(text).flatMap(json =>
      (json.at("name").flatMap(_.strOpt), json.at("workdir").flatMap(_.strOpt).filter(_.startsWith("/")))
        .mapN((name, dir) => Session(CommandName(name), os.Path(dir)))
    )

  /** The refused requests in the text of nono's `audit/<id>/audit-events.ndjson`: one
    * JSON object on each line. A line that is not JSON (nono writes it now) is skipped.
    */
  def denials(events: String, session: Option[Session]): Vector[Denial] =
    events.linesIterator.toVector.flatMap(line =>
      Json.read(line).flatMap(_.at("event")).flatMap { event =>
        val network = event.at("event")
        val denied = event.at("type").flatMap(_.strOpt).contains("network") &&
          network.flatMap(_.at("decision")).flatMap(_.strOpt).contains("deny")
        Option.when(denied)(network).flatten.flatMap(n =>
          (n.at("timestamp_unix_ms").flatMap(_.numOpt), n.at("reason").flatMap(_.strOpt)).mapN((ms, reason) =>
            Denial(java.time.Instant.ofEpochMilli(ms.toLong), session, DenialReason(reason))
          )
        )
      }
    )

  /** The refused requests of the session `id`. */
  def ofSession(state: os.Path, id: NonoSessionId): IO[Vector[Denial]] =
    (
      Files.readIfExists(state / "sessions" / show"$id.json").map(_.flatMap(session)),
      Files.readIfExists(state / "audit" / id.unwrap / "audit-events.ndjson")
    ).mapN((session, events) => events.foldMap(denials(_, session)))

  def line(denial: Denial): IO[String] =
    LocalClock.at(denial.at).map { time =>
      val where = denial.session.fold("?")(s => show"${s.name}  ${s.workdir}")
      show"${time.format(timeFormat)}  $where  ${denial.reason}"
    }

  /** The time of the last `clear`, if there was one. A file that does not hold a
    * number counts as no `clear`.
    */
  def clearedAt(file: os.Path): IO[Option[java.time.Instant]] =
    Files.readIfExists(file).map(_.flatMap(_.trim.toLongOption).map(java.time.Instant.ofEpochMilli))

  def showDenials(config: Config): IO[Unit] = async[IO] {
    val audit = config.state / "audit"
    val ids = IO
      .blocking(if os.isDir(audit) then os.list(audit).filter(os.isDir(_)).map(d => NonoSessionId(d.last)).toVector else Vector.empty)
      .await
    val cleared = clearedAt(config.cleared).await
    val all = ids.flatTraverse(ofSession(config.state, _)).await.filter(d => cleared.forall(d.at.isAfter)).sortBy(_.at)
    if all.isEmpty then Output.plain.println(show"nono's proxy refused no requests (audit: $audit).").await
    else all.traverse_(denial => line(denial).flatMap(Output.plain.println(_))).await
  }

  def clear(config: Config): IO[Unit] =
    IO.realTimeInstant.flatMap(now =>
      IO.blocking(os.makeDir.all(config.cleared / os.up)) *>
        Files.writeWhole(config.cleared, now.toEpochMilli.toString) *>
        Output.plain.println(show"Hid the refused requests until now. agent-denials shows only the new ones.")
    )

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[Config](file).await
    val run = args.action match
      case Action.Show => showDenials(config)
      case Action.Clear => clear(config)
    run.liftToScript.await
    ExitCode.Success
  }
