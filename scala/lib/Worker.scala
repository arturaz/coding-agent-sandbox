// A boss agent and its worker agent (nix/module/workers.nix): `<agent>-mode --worker
// <name>` lets the boss run the worker through `agent-worker` in its sandbox. The
// worker runs outside the boss's sandbox, in the project, started by agent-worker-host.
// This file has what the commands share: the names, the request and the answer on
// the socket, the session of the boss, and how the flag goes from agent-mode to
// agent-sandbox. See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*
import yantl.{Newtype, Validator, ValidatorRule}

/** The name of a worker in `programs.agent-sandbox.workers`. */
object WorkerName extends MatchingText("[a-z0-9][a-z0-9-]{0,62}".r, Noun("the name of a worker"))
type WorkerName = WorkerName.Type

/** The number of a run of a worker in the session of a boss: 1, 2, ... */
object WorkerRunId extends IntNewtype
type WorkerRunId = WorkerRunId.Type

/** How many runs of a worker a session of a boss can start. */
object RunCount extends IntNewtype
type RunCount = RunCount.Type

/** A limit of the turns of an agent: at least 1. */
object Turns
    extends Newtype.ValidatedOf(
      Validator.of(
        ValidatorRule.of[Int, Turns.NotPositive](n => Option.when(n < 1)(Turns.NotPositive(n)))
      )
    ):
  /** Validation error when a limit of turns is not positive. */
  final case class NotPositive(value: Int) derives CanEqual:
    override def toString: String = show"The limit of turns must be 1 or more, not $value."

  given Show[Turns] = Show.show(_.unwrap.toString)

  /** upickle reads only a positive number: else the reading fails with the error. */
  given upickle.default.ReadWriter[Turns] = upickle.default
    .readwriter[Int]
    .bimap(_.unwrap, n => make(n).fold(e => throw IllegalArgumentException(e.toString), identity))

  /** `n` as a limit of turns, or why it is not one. */
  def parse(n: Int): Either[Message, Turns] = make(n).leftMap(e => Message(e.toString))
type Turns = Turns.Type

/** The name of a model, as an agent's `--model` takes it: `opus`, `claude-opus-5-5[1m]`. */
object ModelName extends MatchingText("""[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,99}""".r, Noun("the name of a model"))
type ModelName = ModelName.Type

/** How long an agent thinks (Claude Code's `--effort`). */
enum Effort derives upickle.default.ReadWriter:
  case Low, Medium, High, Max

object Effort:
  given Show[Effort] = Show.show(_.toString.toLowerCase)

/** A permission mode of an agent (Claude Code's `--permission-mode`), from the settings. */
object PermissionMode extends TextNewtype
type PermissionMode = PermissionMode.Type

/** A pattern of tools that an agent can use without a question (Claude Code's
  * `--allowedTools`), from the settings.
  */
object ToolPattern extends TextNewtype
type ToolPattern = ToolPattern.Type

/** A time as milliseconds since 1970 (UTC). */
object EpochMillis extends LongNewtype
type EpochMillis = EpochMillis.Type

/** What the boss can choose for one run of a worker. None: the worker's own setting.
  *
  * @param session
  *   The session of an earlier run, which this run continues. None: a new session.
  * @param maxTurns
  *   At most the worker's `maxTurns`.
  */
final case class WorkerOptions(
    session: Option[AgentSessionId],
    model: Option[ModelName],
    effort: Option[Effort],
    maxTurns: Option[Turns]
) derives upickle.default.ReadWriter

/** A request of `agent-worker` to agent-worker-host, as one line of JSON.
  *
  * The `run` of each case: None is the last run of the session.
  */
enum WorkerRequest derives upickle.default.ReadWriter:
  /** Start a run with `prompt`. */
  case Start(prompt: Prompt, options: WorkerOptions)

  /** Tell the state of a run. */
  case Status(run: Option[WorkerRunId])

  /** Wait until a run ends, at most `within` (and at most the host's limit). */
  case Wait(run: Option[WorkerRunId], within: Seconds)

  /** Stop a run. */
  case Cancel(run: Option[WorkerRunId])

/** How a run of a worker ended. */
enum WorkerEnding derives upickle.default.ReadWriter:
  /** The worker exited with 0, and gave an answer. */
  case Completed

  /** The worker exited with another status, or gave no answer. */
  case Failed

  /** The worker ran longer than its `timeoutSeconds`. */
  case TimedOut

  /** The boss stopped it (`agent-worker cancel`). */
  case Cancelled

  /** The session of the boss ended. */
  case SessionEnded

  /** The program that watched the run stopped before the run ended. */
  case Lost

object WorkerEnding:
  given Show[WorkerEnding] = Show.show {
    case Completed    => "completed"
    case Failed       => "failed"
    case TimedOut     => "timed out"
    case Cancelled    => "cancelled"
    case SessionEnded => "stopped, because the session of the boss ended"
    case Lost         => "lost: the program that watched it stopped"
  }

/** The result of a run of a worker.
  *
  * @param exitStatus
  *   None: the worker did not end by itself.
  * @param session
  *   The worker's session, which `--session` continues. None: the worker gave none.
  * @param turns
  *   None: the worker did not say.
  * @param reply
  *   The worker's last answer, or why there is none.
  * @param log
  *   The directory of the run outside the sandbox, with the prompt, the events and the
  *   result.
  */
final case class WorkerResult(
    run: WorkerRunId,
    worker: WorkerName,
    ending: WorkerEnding,
    exitStatus: Option[ExitStatus],
    session: Option[AgentSessionId],
    turns: Option[TurnCount],
    elapsed: Seconds,
    reply: Either[Message, AgentReply],
    log: os.Path
) derives upickle.default.ReadWriter

/** The answer of agent-worker-host, as one line of JSON. */
enum WorkerResponse derives upickle.default.ReadWriter:
  /** A run started. */
  case Started(run: WorkerRunId, worker: WorkerName, log: os.Path)

  /** A run did not end yet. */
  case Running(run: WorkerRunId, worker: WorkerName, elapsed: Seconds, log: os.Path)

  /** A run ended. */
  case Ended(result: WorkerResult)

  /** agent-worker-host did not do the request. */
  case Refused(why: Message)

/** The ID of a session of a boss: the PID of its agent-sandbox, and the time of its
  * start. The directory of its runs has this name.
  */
object WorkerSessionId extends MatchingText("[0-9]{1,10}-[0-9]{1,20}".r, Noun("the ID of a session"))
type WorkerSessionId = WorkerSessionId.Type

/** The session of a boss with a worker, from agent-sandbox (outside the sandbox) to
  * agent-worker-host. The boss cannot change it.
  *
  * @param pid
  *   The PID of the boss's agent-sandbox. When it ends, the runs of the session stop.
  * @param project
  *   The project of the boss: the worker starts in it.
  */
final case class WorkerSession(worker: WorkerName, id: WorkerSessionId, pid: Pid, project: os.Path)
    derives upickle.default.ReadWriter

object Worker:

  /** The flag `--worker <name>` of agent-mode. */
  val flag: FlagName = FlagName("worker")

  /** The words that give `worker` again, for the command that resumes a session. */
  def words(worker: Option[WorkerName]): Vector[CliWord] =
    worker.toVector.flatMap(w => Vector(flag.word, CliWord(w.unwrap)))

  /** The environment that gives `worker` to agent-sandbox ([[SandboxEnvVar.Worker]]).
    * Nothing without a worker.
    */
  def env(worker: Option[WorkerName]): Env =
    Env(worker.map(w => SandboxEnvVar.Worker.name -> w.unwrap).toMap)

  /** The worker in [[SandboxEnvVar.Worker]], which this then unsets: the agent does not
    * get it. None: it is not set.
    */
  val take: IO[Either[Message, Option[WorkerName]]] =
    Env.take(SandboxEnvVar.Worker.envVar).map(_.filter(_.nonEmpty).traverse(WorkerName.parse))

  /** The environment that gives `session` to agent-worker-host
    * ([[SandboxEnvVar.WorkerSession]]).
    */
  def sessionEnv(session: WorkerSession): Env =
    Env(Map(SandboxEnvVar.WorkerSession.name -> upickle.default.write(session)))

  /** The session in [[SandboxEnvVar.WorkerSession]], or why there is none. */
  val sessionFromEnv: IO[Either[Message, WorkerSession]] =
    IO(sys.env.get(SandboxEnvVar.WorkerSession.name).filter(_.nonEmpty)).map {
      case None => Left(msg"${SandboxEnvVar.WorkerSession} is not set: start the boss with --worker.")

      case Some(json) =>
        Either
          .catchNonFatal(upickle.default.read[WorkerSession](json))
          .leftMap(e => msg"${SandboxEnvVar.WorkerSession} is not a session: ${String.valueOf(e.getMessage)}.")
    }
