// agent-worker-host (nix/module/sandbox.nix): outside the sandbox of a boss agent with
// `--worker <name>`, it does the requests of `agent-worker` (AgentWorker.scala). socat
// runs it for each connection on the session's `worker.sock`. The session of the boss
// (`WorkerSession`, from agent-sandbox) names the worker and the project: the boss
// cannot change them. Only a worker of the settings (`programs.agent-sandbox.workers`)
// runs, in the project, with the arguments of the settings. The boss gives only the
// prompt and the options of `WorkerOptions`, which this checks against the settings.
//
// A run of a worker goes on after the connection closes. `start` makes a directory for
// the run in `stateDir`, outside the sandbox, and starts `agent-worker-host supervise
// <dir>` in a session of its own. That program starts the worker, and stops it after
// its timeout, after `agent-worker cancel`, or when the session of the boss ends. It
// writes the result into the directory. The directory also keeps the prompt and the
// events of the worker, for the user. A session runs one worker at a time, and at most
// `maxRuns` runs. The worker gets none of the variables of agent-sandbox
// (`SandboxEnvVar.all`), and its own sandbox, if it has one, has no worker. Thus a
// worker cannot start a worker. See docs/agent-sandbox.md.
package agentsandbox.worker

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import scala.concurrent.duration.*
import agentsandbox.lib.*
import agentsandbox.lib.given

/** How a worker gets its prompt, and how it gives its answer
  * (`agents.<name>.workerProtocol`).
  */
enum WorkerProtocol derives upickle.default.Reader:
  /** The prompt is the input. The output is Claude Code's `--output-format
    * stream-json`.
    */
  case ClaudeStreamJson

  /** The prompt is one message of agy's `--input-format stream-json` on the input. The
    * output is agy's `--output-format stream-json`.
    */
  case AgyStreamJson

/** The flags of an agent for the settings of a worker (`agents.<name>.workerFlags`).
  * None: the agent has no such flag, thus a worker of it cannot have the setting.
  */
final case class WorkerFlags(
    model: Option[CliWord],
    effort: Option[CliWord],
    maxTurns: Option[CliWord],
    permissionMode: Option[CliWord],
    allowedTools: Option[CliWord]
) derives upickle.default.Reader

/** The command that starts a worker. */
enum WorkerLaunch derives upickle.default.Reader:
  /** The main command of an agent instance: its sandbox (without a worker), or no
    * sandbox when an outside sandbox contains it.
    */
  case Main(program: os.Path)

  /** The command of a mode (without a worker), with the flags of `variant`
    * (`AGENT_SANDBOX_FLAGS`).
    */
  case Mode(program: os.Path, flags: ModeFlags, variant: VariantName)

/** A worker of the settings (`programs.agent-sandbox.workers.<name>`).
  *
  * @param command
  *   The command as the user types it (`claude-work`, `claude-mode sandbox+nix`), for
  *   the messages.
  * @param args
  *   The arguments that make the agent do one prompt and stop (`agents.<name>.workerArgs`).
  * @param resume
  *   How the agent continues a session. None: it cannot, thus `--session` fails.
  * @param model
  *   None: the agent's own model, unless the boss gives one.
  * @param effort
  *   None: the agent's own effort, unless the boss gives one.
  * @param permissionMode
  *   None: the agent's own permission mode.
  * @param allowedTools
  *   The tools that the worker uses without a question. Empty: no flag.
  * @param maxTurns
  *   The limit of turns of each run. The boss can give a lower one. None: no limit.
  * @param timeout
  *   How long a run can take. Then it stops.
  * @param maxRuns
  *   How many runs a session of a boss can start.
  * @param preamble
  *   The text before the prompt of a run that starts a new session. Empty: none.
  */
final case class WorkerSpec(
    name: WorkerName,
    command: CommandName,
    launch: WorkerLaunch,
    args: Vector[CliWord],
    protocol: WorkerProtocol,
    flags: WorkerFlags,
    resume: Option[ResumeSpec],
    model: Option[ModelName],
    effort: Option[Effort],
    permissionMode: Option[PermissionMode],
    allowedTools: Vector[ToolPattern],
    maxTurns: Option[Turns],
    timeout: Seconds,
    maxRuns: RunCount,
    preamble: Prompt
) derives upickle.default.Reader

/** The settings that nix/module/sandbox.nix writes for agent-worker-host.
  *
  * @param stateDir
  *   The directory of the runs, outside the sandbox and the agents' home.
  * @param waitLimit
  *   How long one request waits for the end of a run. socat waits longer.
  */
final case class HostConfig(stateDir: os.Path, waitLimit: Seconds, workers: Vector[WorkerSpec])
    derives upickle.default.Reader

/** A run as `start` asked for it, in its directory (`request.json`). The supervisor
  * starts the worker from it.
  *
  * @param sessionPid
  *   The PID of the boss's agent-sandbox. When it ends, the run stops.
  */
final case class RunRecord(
    run: WorkerRunId,
    worker: WorkerName,
    prompt: Prompt,
    options: WorkerOptions,
    project: os.Path,
    sessionPid: Pid,
    started: EpochMillis
) derives upickle.default.ReadWriter

/** The command, the environment and the input that start a run of a worker. */
final case class Launch(words: CommandWords, env: Env, input: String)

/** The directory of a run, outside the sandbox. */
final case class RunDir(id: WorkerRunId, root: os.Path):
  val request: os.Path = root / "request.json"
  val input: os.Path = root / "input"
  val events: os.Path = root / "events.jsonl"
  val errors: os.Path = root / "stderr.log"
  val supervisorLog: os.Path = root / "supervisor.log"
  val result: os.Path = root / "result.json"
  // The supervisor holds it (`flock`) while the run goes on.
  val lock: os.Path = root / "lock"
  // `cancel` makes it. The supervisor then stops the worker.
  val cancel: os.Path = root / "cancel"

/** What agent-worker-host does. */
enum HostAction:
  /** Do one request of `agent-worker` on the input, and write the answer. */
  case Serve

  /** Start the run in `dir`, watch it, and write its result. */
  case Supervise(dir: java.nio.file.Path)

object Host:
  val name: CommandName = CommandName("agent-worker-host")

  /** The longest request: a prompt can be long. */
  val requestLimit: Bytes = Bytes(4L * 1024 * 1024)

  /** How often the supervisor and a wait look at a run. */
  val pollEvery: FiniteDuration = 1.second

  /** How long the worker's processes have to stop after TERM. Then they get KILL. */
  val stopWait: Seconds = Seconds(10)

  /** How long `start` waits for the supervisor to take the lock of the run. */
  val supervisorStart: FiniteDuration = 10.seconds

  /** How long `cancel` waits for the end of the run. */
  val cancelWait: FiniteDuration = stopWait.duration + 5.seconds

  val command: Command[HostAction] =
    val supervise = Opts.subcommand("supervise", "Start a run of a worker and watch it (agent-worker-host starts it).")(
      Opts.argument[java.nio.file.Path]("dir").map(HostAction.Supervise(_))
    )
    Command(name.unwrap, Help("Do a request of agent-worker: start or watch a run of a worker agent, outside the sandbox of its boss.").unwrap)(
      supervise.withDefault(HostAction.Serve)
    )

  /** The directory of the runs of `session`. */
  def sessionDir(config: HostConfig, session: WorkerSession): os.Path =
    config.stateDir / Files.projectId(session.project) / session.id.unwrap

  /** The runs in `dir`, by their numbers. */
  def runsIn(dir: os.Path): IO[Vector[RunDir]] = IO.blocking {
    if !os.isDir(dir) then Vector.empty
    else os.list(dir).toVector.flatMap(p => p.last.toIntOption.filter(_ > 0).map(n => RunDir(WorkerRunId(n), p))).sortBy(_.id.unwrap)
  }

  /** The words of `flag` with `value`. Nothing without a value. Fails when the agent has
    * no such flag.
    */
  def flagWords(spec: WorkerSpec, what: Noun, flag: Option[CliWord], value: Option[CliWord]): Either[Message, Vector[CliWord]] =
    (flag, value) match
      case (_, None)          => Right(Vector.empty)
      case (Some(f), Some(v)) => Right(Vector(f, v))
      case (None, Some(_))    => Left(msg"The worker ${spec.name} (${spec.command}) takes no $what.")

  /** How `spec` starts a run with `prompt` and `options`, or why it cannot. */
  def launchOf(spec: WorkerSpec, prompt: Prompt, options: WorkerOptions): Either[Message, Launch] =
    val program = spec.launch match
      case WorkerLaunch.Main(p) => Right((p, Env.empty))

      case WorkerLaunch.Mode(p, flags, variant) => flags.variant(variant.words.flags).map(v => (p, ModeFlagsEnv.env(v.added)))
    val turns = (options.maxTurns, spec.maxTurns) match
      case (Some(asked), Some(limit)) if asked.unwrap > limit.unwrap =>
        Left(msg"--max-turns $asked is more than the limit of the worker ${spec.name} ($limit).")

      case (asked, limit) => Right(asked.orElse(limit))
    val resume = options.session.traverse(id =>
      spec.resume.toRight(msg"The worker ${spec.name} (${spec.command}) cannot continue a session.").map(_.argsFor(id))
    )
    val tools = Option.when(spec.allowedTools.nonEmpty)(CliWord(spec.allowedTools.map(_.unwrap).mkString(",")))
    for
      (exe, env) <- program
      limit <- turns
      model <- flagWords(spec, Noun("model"), spec.flags.model, options.model.orElse(spec.model).map(m => CliWord(m.unwrap)))
      effort <- flagWords(spec, Noun("effort"), spec.flags.effort, options.effort.orElse(spec.effort).map(e => CliWord(e.show)))
      maxTurns <- flagWords(spec, Noun("limit of turns"), spec.flags.maxTurns, limit.map(t => CliWord(t.show)))
      permission <- flagWords(spec, Noun("permission mode"), spec.flags.permissionMode, spec.permissionMode.map(m => CliWord(m.unwrap)))
      allowed <- flagWords(spec, Noun("list of tools"), spec.flags.allowedTools, tools)
      resumed <- resume
    yield
      // The preamble only starts a session: a continued session has it already.
      val text =
        if options.session.isEmpty && spec.preamble.unwrap.trim.nonEmpty then show"${spec.preamble}\n\n$prompt"
        else prompt.unwrap
      val input = spec.protocol match
        case WorkerProtocol.ClaudeStreamJson => text
        case WorkerProtocol.AgyStreamJson    => AgentStream.agyMessage(Vector(text))
      val words = Vector(CliWord.of(exe), spec.args, model, effort, maxTurns, permission, allowed, resumed.toVector.flatten).flatten
      Launch(CommandWords(words.map(_.unwrap)), env, input)

  /** The seconds from `started` to now. */
  def elapsedSince(started: EpochMillis): IO[Seconds] =
    IO.realTime.map(now => Seconds(((now.toMillis - started.unwrap) / 1000).toInt.max(0)))

  /** The record of the run in `dir`. */
  def recordOf(dir: RunDir): ScriptT[RunRecord] = async[ScriptT] {
    val text = Files.readIfExists(dir.request).liftToScript.await.toRight(msg"${dir.request} does not exist.").orFail.await
    Json.decode[RunRecord](text, Noun(dir.request.toString), Noun("a run")).await
  }

  /** The state of the run in `dir`. The lock first: the supervisor writes the result,
    * and then lets the lock go. A run without the lock and without a result is lost.
    */
  def stateOf(dir: RunDir): ScriptT[WorkerResponse] = async[ScriptT] {
    val record = recordOf(dir).await
    val running = Files.isLocked(dir.lock).liftToScript.await
    val elapsed = elapsedSince(record.started).liftToScript.await
    if running then WorkerResponse.Running(record.run, record.worker, elapsed, dir.root)
    else
      Files.readIfExists(dir.result).liftToScript.await match
        case Some(text) => WorkerResponse.Ended(Json.decode[WorkerResult](text, Noun(dir.result.toString), Noun("a result")).await)

        case None =>
          WorkerResponse.Ended(
            WorkerResult(record.run, record.worker, WorkerEnding.Lost, None, None, None, elapsed, Left(msg"no result."), dir.root)
          )
  }

  /** Whether `response` says that the run ended. */
  def ended(response: WorkerResponse): Boolean = response match
    case WorkerResponse.Ended(_) | WorkerResponse.Refused(_)                  => true
    case WorkerResponse.Started(_, _, _) | WorkerResponse.Running(_, _, _, _) => false

  /** The run `run` of the session in `dir` (None: the last). */
  def findRun(dir: os.Path, run: Option[WorkerRunId]): ScriptT[RunDir] = async[ScriptT] {
    val runs = runsIn(dir).liftToScript.await
    run match
      case None     => runs.lastOption.toRight(msg"This session has no run of a worker yet.").orFail.await
      case Some(id) => runs.find(_.id == id).toRight(msg"This session has no run $id.").orFail.await
  }

  /** Starts a run of `spec` with `prompt`, when no other run of the session goes on. */
  def start(config: HostConfig, spec: WorkerSpec, session: WorkerSession, prompt: Prompt, options: WorkerOptions): ScriptT[WorkerResponse] =
    val dir = sessionDir(config, session)
    // The launch only checks the request here. The supervisor makes it again.
    launchOf(spec, prompt, options).orFail >>
      Files.exclusiveLock(dir / "start.lock").inScript.use(_ =>
        async[ScriptT] {
          val runs = runsIn(dir).liftToScript.await
          val busy = runs.lastOption.traverse(r => Files.isLocked(r.lock).map(Option.when(_)(r.id))).liftToScript.await.flatten
          busy.traverse_(id =>
            fail[Unit](msg"Run $id goes on. Wait for its end (agent-worker wait), or stop it (agent-worker cancel).")
          ).await
          failUnless(runs.size < spec.maxRuns.unwrap)(
            msg"This session started ${spec.maxRuns} runs of ${spec.name}, its limit (maxRunsPerSession). Start a new session of the boss."
          ).await
          val id = WorkerRunId(runs.lastOption.fold(0)(_.id.unwrap) + 1)
          val run = RunDir(id, dir / id.show)
          val started = IO.realTime.map(t => EpochMillis(t.toMillis)).liftToScript.await
          val record = RunRecord(id, spec.name, prompt, options, session.project, session.pid, started)
          Files.writePrivate(run.request, upickle.default.write(record, indent = 2)).liftToScript.await
          val self = IO(sys.env.get("SCRIPTS_COMMAND").filter(_.nonEmpty)).liftToScript.await
            .toRight(msg"SCRIPTS_COMMAND is not set.")
            .orFail
            .await
          val pid = Proc
            .spawnDetached(
              CommandWords(Vector(self, "supervise", run.root.toString)),
              session.project,
              run.supervisorLog,
              unset = SandboxEnvVar.all
            )
            .liftToScript
            .await
          val locked = Poll.within(Files.isLocked(run.lock), 50.millis, supervisorStart)(identity).liftToScript.await
          val done = IO.blocking(os.exists(run.result)).liftToScript.await
          failUnless(locked || done)(msg"The run did not start (process $pid). See ${run.supervisorLog}.").await
          WorkerResponse.Started(id, spec.name, run.root)
        }
      )

  /** Does `request` for the session in the environment, and gives the answer. */
  def handle(config: HostConfig, request: WorkerRequest): ScriptT[WorkerResponse] = async[ScriptT] {
    val session = Worker.sessionFromEnv.liftToScript.await.orFail.await
    val spec = config.workers.find(_.name == session.worker).toRight(msg"The settings have no worker ${session.worker}.").orFail.await
    val dir = sessionDir(config, session)
    request match
      case WorkerRequest.Start(prompt, options) => start(config, spec, session, prompt, options).await
      case WorkerRequest.Status(run)            => findRun(dir, run).flatMap(stateOf).await

      case WorkerRequest.Wait(run, within) =>
        val found = findRun(dir, run).await
        val limit = within.unwrap.min(config.waitLimit.unwrap).max(1)
        val state = stateOf(found).value
        Poll.within(state, pollEvery, limit.seconds)(_.fold(_ => true, ended)).liftToScript.await match
          case Right(response)          => response
          case Left(Fail(message, _))   => fail[WorkerResponse](message).await
          case Left(Exit(code))         => exit[WorkerResponse](code).await

      case WorkerRequest.Cancel(run) =>
        val found = findRun(dir, run).await
        stateOf(found).await match
          case r: WorkerResponse.Running =>
            Files.writeWholePrivate(found.cancel, "").liftToScript.await
            val state = stateOf(found).value
            Poll.within(state, pollEvery, cancelWait)(_.fold(_ => true, ended)).liftToScript.await match
              case Right(response)        => response
              case Left(Fail(message, _)) => fail[WorkerResponse](message).await
              case Left(Exit(_))          => r

          case other => other
  }

  /** Writes `response` as one line of JSON. */
  def answer(response: WorkerResponse): IO[Unit] = Output.plain.println(upickle.default.write(response))

  /** Reads one request on the input, and writes the answer. A failure is the answer
    * `Refused`, with why.
    */
  def serve(config: HostConfig): ScriptT[ExitCode] = async[ScriptT] {
    val response = (async[ScriptT] {
      val line = UnixSocket
        .readLine(FileDescriptor.stdin, requestLimit)
        .liftToScript
        .await
        .toRight(msg"No request, or a request longer than $requestLimit bytes.")
        .orFail
        .await
      val request = Json.decode[WorkerRequest](line.unwrap, Noun("The request"), Noun("a request of agent-worker")).await
      handle(config, request).await
    }).value.liftToScript.await match
      case Right(r)               => r
      case Left(Fail(message, _)) => WorkerResponse.Refused(message)
      case Left(Exit(code))       => WorkerResponse.Refused(msg"agent-worker-host stopped with the exit code ${code.code}.")
    answer(response).liftToScript.await
    ExitCode.Success
  }

  /** Why the supervisor stops a run that goes on. None: it goes on. */
  def stopReason(dir: RunDir, record: RunRecord, deadline: FiniteDuration): IO[Option[WorkerEnding]] =
    (IO.blocking(os.exists(dir.cancel)), Proc.isAlive(record.sessionPid), IO.monotonic).mapN((cancelled, alive, now) =>
      if cancelled then Some(WorkerEnding.Cancelled)
      else if !alive then Some(WorkerEnding.SessionEnded)
      else if now >= deadline then Some(WorkerEnding.TimedOut)
      else None
    )

  /** Waits for the end of the worker `pid`. Stops it for a reason of `stopReason`. Gives
    * its exit status, and why it stopped (None: it ended by itself).
    */
  def watch(dir: RunDir, record: RunRecord, pid: Pid, deadline: FiniteDuration): IO[(Option[ExitStatus], Option[WorkerEnding])] =
    Proc.endedChild(pid).flatMap {
      case Some(status) => IO.pure((Some(status), None))

      case None =>
        stopReason(dir, record, deadline).flatMap {
          case None => IO.sleep(pollEvery) >> watch(dir, record, pid, deadline)

          case Some(reason) =>
            Proc.stopProcessGroup(pid, stopWait) >> Proc.endedChild(pid).map(_ => (None, Some(reason)))
        }
    }

  /** Starts the run in `root`, watches it, and writes its result. It holds the lock of
    * the run until the result is there.
    */
  def supervise(config: HostConfig, root: os.Path): ScriptT[ExitCode] =
    val id = root.last.toIntOption.map(WorkerRunId(_))
    id.toRight(msg"$root is not the directory of a run.").orFail.flatMap(id =>
      val dir = RunDir(id, root)
      Files.exclusiveLock(dir.lock).inScript.use(_ =>
        async[ScriptT] {
          val record = recordOf(dir).await
          val spec = config.workers.find(_.name == record.worker).toRight(msg"The settings have no worker ${record.worker}.").orFail.await
          val launch = launchOf(spec, record.prompt, record.options).orFail.await
          Files.writePrivate(dir.input, launch.input).liftToScript.await
          val deadline = IO.monotonic.map(_ + spec.timeout.duration).liftToScript.await
          val pid = Proc
            .spawnDetached(
              launch.words,
              record.project,
              dir.events,
              launch.env,
              unset = SandboxEnvVar.all,
              input = dir.input,
              errorLog = Some(dir.errors)
            )
            .liftToScript
            .await
          val (status, stopped) = watch(dir, record, pid, deadline).liftToScript.await
          // The worker's other processes (its tools), when the worker left them.
          Proc.stopProcessGroup(pid, stopWait).liftToScript.await
          val events = Files.readIfExists(dir.events).liftToScript.await.getOrElse("")
          val outcome = spec.protocol match
            case WorkerProtocol.ClaudeStreamJson => AgentStream.claudeOutcome(Stdout(events))
            case WorkerProtocol.AgyStreamJson    => AgentStream.agyOutcome(Stdout(events))
          val ending = stopped.getOrElse(
            if status.exists(_.isSuccess) && outcome.reply.isRight then WorkerEnding.Completed else WorkerEnding.Failed
          )
          val elapsed = elapsedSince(record.started).liftToScript.await
          val result = WorkerResult(id, spec.name, ending, status, outcome.session, outcome.turns, elapsed, outcome.reply, dir.root)
          Files.writeWholePrivate(dir.result, upickle.default.write(result, indent = 2)).liftToScript.await
          ExitCode.Success
        }
      )
    )

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, action) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[HostConfig](file).await
    action match
      case HostAction.Serve          => serve(config).await
      case HostAction.Supervise(dir) => supervise(config, os.Path(dir)).await
  }
