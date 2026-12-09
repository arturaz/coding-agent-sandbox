// agent-worker (nix/module/sandbox.nix): in the sandbox of a boss agent that started
// with `<agent>-mode --worker <name>`, it gives a prompt to the worker agent and shows
// its answer. It sends each request to agent-worker-host (AgentWorkerHost.scala) on the
// socket `worker.sock` of the session. agent-worker-host runs outside the sandbox, and
// it alone chooses the worker, its directory (the project) and its arguments. The boss
// gives only the prompt, and a session to continue, a model, an effort and a limit of
// turns. `run` starts a run and waits for its end. `start`, `wait`, `status` and
// `cancel` let the boss do other work while a long run goes on: a command of the boss
// can have a time limit. See docs/agent-sandbox.md.
package agentsandbox.worker

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Argument, Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The settings that nix/module/sandbox.nix writes for `agent-worker`.
  *
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param waitStep
  *   How long one request waits for the end of a run. Then `agent-worker` shows that
  *   the run goes on, and asks again. At most the host's limit.
  */
final case class ClientConfig(socket: os.RelPath, waitStep: Seconds) derives upickle.default.Reader

/** Where the prompt comes from. */
enum PromptSource:
  /** The input of `agent-worker`. */
  case Input

  /** A file in the project, as the boss gives it (relative to the current directory). */
  case File(path: java.nio.file.Path)

/** How `agent-worker` shows the answer. */
enum Format:
  /** Text for a person or an agent to read. */
  case Text

  /** The answer of agent-worker-host as JSON (`WorkerResponse`). */
  case Json

/** What `agent-worker` does.
  *
  * The `run` of each case: None is the last run of the session.
  */
enum ClientAction:
  /** Start a run and wait for its end. */
  case Run(prompt: PromptSource, options: WorkerOptions)

  /** Start a run, and do not wait. */
  case Start(prompt: PromptSource, options: WorkerOptions)

  /** Wait for the end of a run, at most `within`. None: until it ends. */
  case Wait(run: Option[WorkerRunId], within: Option[Seconds])

  /** Show the state of a run. */
  case Status(run: Option[WorkerRunId])

  /** Stop a run. */
  case Cancel(run: Option[WorkerRunId])

final case class ClientArgs(action: ClientAction, format: Format)

object Main:
  val name: CommandName = CommandName("agent-worker")

  /** The largest answer that `agent-worker` reads: a worker's answer can be long. */
  val answerLimit: Bytes = Bytes(64L * 1024 * 1024)

  val effortChoice: Choice[Effort] = Choice.listed(Noun("effort"), Effort.values.toVector)

  val options: Opts[WorkerOptions] =
    val session = Opts
      .option[AgentSessionId](
        "session",
        "Continue the worker's session with this ID (the answer of an earlier run shows it). Without it: a new session."
      )(using Argument.from("session-id")(raw => AgentSessionId.parse(raw).toValidNel(show"Not a UUID session ID: $raw.")))
      .orNone
    val model = Opts
      .option[ModelName]("model", "Use this model in place of the worker's model.")(using
        Argument.from("model")(raw => ModelName.parse(raw).leftMap(_.unwrap).toValidatedNel)
      )
      .orNone
    val effort = Opts.option[Effort]("effort", "Use this effort in place of the worker's effort.")(using effortChoice.argument).orNone
    val maxTurns = Opts
      .option[Int]("max-turns", "Stop the worker after this many turns. At most the worker's own limit.", metavar = "n")
      .mapValidated(n => Turns.parse(n).leftMap(_.unwrap).toValidatedNel)
      .orNone
    (session, model, effort, maxTurns).mapN(WorkerOptions.apply)

  val prompt: Opts[PromptSource] =
    Opts
      .option[java.nio.file.Path]("prompt-file", "Read the prompt from this file in the project. Without it: from the input.")
      .map(PromptSource.File(_))
      .withDefault(PromptSource.Input)

  val run: Opts[Option[WorkerRunId]] =
    Opts.option[Int]("run", "The number of the run. Without it: the last run.", metavar = "n").map(WorkerRunId(_)).orNone

  val format: Opts[Format] = Opts.flag("json", "Show the answer as JSON.").as(Format.Json).withDefault(Format.Text)

  val command: Command[ClientArgs] =
    def sub(name: String, help: String)(action: Opts[ClientAction]): Opts[ClientArgs] =
      Opts.subcommand(name, help)((action, format).mapN(ClientArgs.apply))
    val within = Opts
      .option[Int]("seconds", "Wait at most this long. Without it: until the run ends.", metavar = "n")
      .mapValidated(n => if n > 0 then Seconds(n).validNel else show"--seconds must be 1 or more, not $n.".invalidNel)
      .orNone
    val parsed =
      sub("run", "Give the prompt to the worker, wait until it ends, and show its answer.")(
        (prompt, options).mapN(ClientAction.Run.apply)
      ) orElse sub("start", "Give the prompt to the worker, and do not wait. Then use wait.")(
        (prompt, options).mapN(ClientAction.Start.apply)
      ) orElse sub("wait", "Wait until a run ends, and show its answer.")(
        (run, within).mapN(ClientAction.Wait.apply)
      ) orElse sub("status", "Show the state of a run.")(run.map(ClientAction.Status(_))) orElse
        sub("cancel", "Stop a run.")(run.map(ClientAction.Cancel(_)))
    Command(
      name.unwrap,
      Help(
        "Give a prompt to the worker agent of this session (--worker), which works in the project outside this sandbox. Examine its changes, and continue its session with --session until the work is done."
      ).unwrap
    )(parsed)

  /** The prompt from `source`. A file must be in the project. */
  def readPrompt(source: PromptSource): ScriptT[Prompt] = async[ScriptT] {
    val text = source match
      case PromptSource.Input => IO.blocking(String(System.in.readAllBytes(), "UTF-8")).liftToScript.await

      case PromptSource.File(raw) =>
        val cwd = IO(os.pwd).liftToScript.await
        val project = VcsRoot.of(cwd).liftToScript.await.getOrElse(cwd)
        val file = os.Path(raw, cwd)
        failUnless(file.startsWith(project))(msg"$file is not in the project $project.").await
        Files.readIfExists(file).liftToScript.await.toRight(msg"$file is not a file.").orFail.await
    failUnless(text.trim.nonEmpty)(msg"The prompt is empty. Give it on the input or with --prompt-file.").await
    Prompt(text)
  }

  /** The answer of agent-worker-host on `socket` to `request`. Fails when it refuses. */
  def ask(socket: UnixSocketPath, request: WorkerRequest): ScriptT[WorkerResponse] = async[ScriptT] {
    val fd = UnixSocket.connect(socket).liftToScript.await.toRight(msg"Could not connect to $socket.").orFail.await
    val line = (UnixSocket.writeAll(fd, upickle.default.write(request) + "\n").flatMap(sent =>
      if sent then UnixSocket.readLine(fd, answerLimit) else IO.pure(None)
    ) <* UnixSocket.close(fd)).liftToScript.await
    val answer = line.toRight(msg"agent-worker-host gave no answer. Its log is outside the sandbox.").orFail.await
    Json.decode[WorkerResponse](answer.unwrap, Noun("The answer of agent-worker-host"), Noun("an answer")).await match
      case WorkerResponse.Refused(why) => fail[WorkerResponse](why).await
      case other                       => other
  }

  /** Waits until `run` ends, at most `within` (None: until it ends), with one request
    * each `step`. Shows on stderr that the run goes on.
    */
  def waitFor(socket: UnixSocketPath, run: Option[WorkerRunId], within: Option[Seconds], step: Seconds): ScriptT[WorkerResponse] =
    def loop(left: Option[Int]): ScriptT[WorkerResponse] = async[ScriptT] {
      val wait = Seconds(left.fold(step.unwrap)(_.min(step.unwrap)))
      ask(socket, WorkerRequest.Wait(run, wait)).await match
        case r: WorkerResponse.Running =>
          val rest = left.map(_ - wait.unwrap)
          if rest.exists(_ <= 0) then r
          else
            progress(msg"Run ${r.run} of ${r.worker} goes on (${r.elapsed} seconds).").liftToScript.await
            loop(rest).await

        case other => other
    }
    loop(within.map(_.unwrap))

  /** The text of `response` for the boss. */
  def text(response: WorkerResponse): Help = response match
    case WorkerResponse.Started(run, worker, log) =>
      Help(show"Run $run of $worker started. Wait for it with: agent-worker wait --run $run\nLog (outside the sandbox): $log")

    case WorkerResponse.Running(run, worker, elapsed, log) =>
      Help(show"Run $run of $worker goes on ($elapsed seconds). Wait for it with: agent-worker wait --run $run\nLog (outside the sandbox): $log")

    case WorkerResponse.Ended(r) =>
      val status = r.exitStatus.fold("")(s => show", exit status $s")
      val turns = r.turns.fold("")(t => show", $t turns")
      val session = r.session.fold("Session: none.")(id => show"Session: $id. Continue it with: agent-worker run --session $id")
      val answer = r.reply.fold(why => show"No answer: $why", reply => show"Answer:\n$reply")
      Help(
        show"""Run ${r.run} of ${r.worker}: ${r.ending}$status, ${r.elapsed} seconds$turns.
              |$session
              |Log (outside the sandbox): ${r.log}
              |$answer""".stripMargin
      )

    case WorkerResponse.Refused(why) => Help(why.unwrap)

  /** The exit code for `response`: an error when a run ended without success. */
  def exitCodeOf(response: WorkerResponse): ExitCode = response match
    case WorkerResponse.Ended(r) =>
      r.ending match
        case WorkerEnding.Completed => ExitCode.Success
        case WorkerEnding.Failed | WorkerEnding.TimedOut | WorkerEnding.Cancelled | WorkerEnding.SessionEnded |
            WorkerEnding.Lost =>
          ExitCode.Error

    case WorkerResponse.Refused(_)                                    => ExitCode.Error
    case WorkerResponse.Started(_, _, _) | WorkerResponse.Running(_, _, _, _) => ExitCode.Success

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readConfig[ClientConfig](file).await
    val sockets = UnixSocket.sandboxSockets.liftToScript.await
      .toRight(msg"agent-worker works only in the sandbox of an agent that started with --worker <name>.")
      .orFail
      .await
    val socket = UnixSocketPath.parse(sockets / config.socket).orFail.await
    val exists = IO.blocking(os.exists(socket.unwrap)).liftToScript.await
    failUnless(exists)(
      msg"This session has no worker. Start the agent with --worker <name> (see <agent>-mode --help)."
    ).await
    val response = args.action match
      case ClientAction.Run(source, opts) =>
        val prompt = readPrompt(source).await
        ask(socket, WorkerRequest.Start(prompt, opts)).await match
          case WorkerResponse.Started(run, worker, log) =>
            progress(msg"Run $run of $worker started. Its log is outside the sandbox: $log.").liftToScript.await
            waitFor(socket, Some(run), None, config.waitStep).await

          case other => other

      case ClientAction.Start(source, opts) => ask(socket, WorkerRequest.Start(readPrompt(source).await, opts)).await
      case ClientAction.Wait(run, within)   => waitFor(socket, run, within, config.waitStep).await
      case ClientAction.Status(run)         => ask(socket, WorkerRequest.Status(run)).await
      case ClientAction.Cancel(run)         => ask(socket, WorkerRequest.Cancel(run)).await
    val shown = args.format match
      case Format.Text => text(response).unwrap
      case Format.Json => upickle.default.write(response)
    Output.plain.println(shown).liftToScript.await
    exitCodeOf(response)
  }
