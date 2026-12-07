// agent-summarize (nix/module/summarize.nix): gives the text on its input and the
// prompt (its argument) to the coding agents of its order, one after the other, and
// prints the first answer. An agent that fails, answers nothing or takes longer than
// `timeout` gives the turn to the next. With `--agent`, `--profile` or `--mode`, it
// asks only that agent, in that profile and mode. Each agent starts with its main
// command or with the command of a mode. The main command is the sandbox, or no
// sandbox when an outside sandbox contains the profile. The agent gets its arguments
// for one prompt without tools, and starts in an empty directory. Thus it reads no
// project's instructions. See docs/agent-sandbox.md.
package agentsandbox.summarize

import cats.effect.{ExitCode, IO}
import cats.effect.std.Console
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Argument, Command, Opts}
import java.util.concurrent.TimeoutException
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The command of a mode of an instance (`<name>-mode <mode>`). It gets the flags in
  * `AGENT_SANDBOX_FLAGS`.
  */
final case class ModeCommand(name: ModeName, program: os.Path, flags: ModeFlags) derives upickle.default.Reader

/** How an agent gets the prompt and the text, and how it gives its answer
  * (`agents.<name>.summarizeProtocol`).
  */
enum Protocol derives upickle.default.Reader:
  /** The prompt is the last argument, and the text comes on the agent's input. The
    * answer is all of the agent's output.
    */
  case Print

  /** The prompt and the text come on the agent's input, as one message of agy's
    * `--input-format stream-json`. The answer is the `response` of the last `result`
    * event of its output (`--output-format stream-json`). An argument cannot hold a
    * large text, but the input can.
    */
  case AgyStreamJson

/** The ID of a conversation that agy keeps. */
object AgyConversation extends TextNewtype
type AgyConversation = AgyConversation.Type

/** An agent, or one of its profiles, that can answer one prompt.
  *
  * @param command
  *   The instance's command (`claude`, `claude-work`). The messages show it.
  * @param profile
  *   The profile's name. None when the agent has no profiles.
  * @param isDefault
  *   Whether `<agent>` starts this instance: the default profile, or the agent without
  *   profiles.
  * @param args
  *   The arguments that make the agent answer one prompt and stop, without tools
  *   (`agents.<name>.summarizeArgs`).
  * @param main
  *   The instance's main command (nix/module/sandbox.nix).
  * @param modes
  *   The command of each mode.
  */
final case class Instance(
    command: CommandName,
    agent: AgentName,
    profile: Option[ProfileName],
    isDefault: Boolean,
    args: Vector[CliWord],
    protocol: Protocol,
    main: os.Path,
    modes: Vector[ModeCommand]
) derives upickle.default.Reader

/** An agent, a profile and a mode to ask.
  *
  * @param profile
  *   None: the default profile, or the agent itself when it has no profiles.
  * @param mode
  *   The mode, or a variant of it with flags (`sandbox+open`). None: the instance's
  *   main command.
  */
final case class Entry(agent: AgentName, profile: Option[ProfileName], mode: Option[VariantName])
    derives upickle.default.Reader

/** A command to ask, as an [[Entry]] names it.
  *
  * @param name
  *   The command as the user types it (`claude-work`, `claude-mode home`). The
  *   messages show it.
  * @param env
  *   The flags of the mode (`AGENT_SANDBOX_FLAGS`). Empty: no flags.
  */
final case class Asked(name: CommandName, program: os.Path, args: Vector[CliWord], protocol: Protocol, env: Env)

/** The settings nix/module/summarize.nix writes.
  *
  * @param directory
  *   The empty directory that the agents start in. This program makes it.
  * @param timeout
  *   How long it waits for the answer of one agent.
  * @param instances
  *   All that `--agent`, `--profile` and `--mode` can choose.
  * @param order
  *   The agents to ask without `--agent`, `--profile` and `--mode`, in this order.
  */
final case class Config(directory: os.Path, timeout: Seconds, instances: Vector[Instance], order: Vector[Entry])
    derives upickle.default.Reader

/** Which agents to ask. */
enum Pick:
  /** Those of the settings' order. */
  case Order

  /** Only one, from `--agent`, `--profile` and `--mode`.
    *
    * @param agent
    *   None: the only agent of the settings.
    */
  case One(agent: Option[AgentName], profile: Option[ProfileName], mode: Option[VariantName])

final case class Args(pick: Pick, prompt: Prompt)

object Main:
  val name: CommandName = CommandName("agent-summarize")

  def agentChoice(config: Option[Config]): Choice[AgentName] =
    Choice.named(Noun("agent"), config.toVector.flatMap(_.instances.map(_.agent)).distinct)

  def profileChoice(config: Option[Config]): Choice[ProfileName] =
    Choice.named(Noun("profile"), config.toVector.flatMap(_.instances.flatMap(_.profile)).distinct)

  def modeChoice(config: Option[Config]): Choice[ModeName] =
    Choice.named(
      Noun("mode"),
      config.toVector.flatMap(_.instances.flatMap(_.modes.map(_.name))).distinct
    )

  def commandFor(config: Option[Config]): Command[Args] =
    val agent = Opts.option[AgentName]("agent", "Ask only this agent (default: the only one).")(using
      agentChoice(config).argument
    )

    val profile = Opts.option[ProfileName]("profile", "Ask it in this profile (default: its default profile).")(using
      profileChoice(config).argument
    )

    // A mode, or a variant of it with flags (`sandbox+open`). Completion offers the
    // modes, by the metavar of `modeChoice`.
    val mode = Opts.option[VariantName]("mode", "Ask it in this mode (default: its main command), or in a variant of it with flags: sandbox+open.")(using
      Argument.from(modeChoice(config).metavar.unwrap)(VariantName(_).validNel)
    )

    val pick = (agent.orNone, profile.orNone, mode.orNone).mapN {
      case (None, None, None) => Pick.Order
      case (a, p, m)          => Pick.One(a, p, m)
    }

    Command(
      name.unwrap,
      Help(
        "Ask the coding agents, in the order of the settings, about the text on the input, and print the first answer. With --agent, --profile or --mode, ask only that one."
      ).unwrap
    )((pick, Opts.argument[String]("prompt").map(Prompt(_))).mapN(Args.apply))

  def spec(config: Option[Config]): CliSpec[Args] =
    CliSpec(
      commandFor(config),
      agentChoice(config).choices |+| profileChoice(config).choices |+| modeChoice(config).choices
    )

  val readConfig: os.Path => ScriptT[Config] = Service.readUserConfig[Config]

  /** What `entry` names in `config`, or why it names nothing. */
  def find(config: Config, entry: Entry): Either[Message, Asked] =
    val what = entry.profile.fold(show"${entry.agent}")(p => show"${entry.agent} (profile $p)")

    val instance = config.instances.find(i =>
      i.agent == entry.agent && entry.profile.fold(i.isDefault)(p => i.profile.contains(p))
    )

    instance.toRight(msg"$what cannot summarize, or does not exist.").flatMap(i =>
      entry.mode match
        case None => Right(Asked(i.command, i.main, i.args, i.protocol, Env.empty))

        case Some(variant) =>
          val words = variant.words
          i.modes
            .find(_.name == words.mode)
            .toRight(msg"$what does not have the mode ${words.mode}.")
            .flatMap(m => m.flags.variant(words.flags).map(m -> _))
            .map((m, v) =>
              val typed = (Vector(show"${i.command}-mode", v.mode.show) ++ v.words.map(_.show)).mkString(" ")
              Asked(CommandName(typed), m.program, i.args, i.protocol, ModeFlagsEnv.env(v.added))
            )
    )

  /** The agents to ask. */
  def chosen(config: Config, pick: Pick): Either[Message, Vector[Asked]] = pick match
    case Pick.Order => config.order.traverse(find(config, _))

    case Pick.One(agent, profile, mode) =>
      val agents = config.instances.map(_.agent).distinct

      val only = agents match
        case Vector(one) => Right(one)
        case _           => Left(msg"Give --agent: there is more than one agent (${agents.mkString_(", ")}).")

      agent.fold(only)(Right(_)).flatMap(a => find(config, Entry(a, profile, mode))).map(Vector(_))

  /** The message of agy's `--input-format stream-json` with `prompt` and `input`, as
    * one line. Each is a block of text.
    */
  def agyMessage(prompt: Prompt, input: Stdout): String =
    val blocks = Vector(prompt.unwrap, input.unwrap).map(text => ujson.Obj("type" -> "text", "text" -> text))
    ujson.Obj("event" -> "user", "message" -> ujson.Obj("content" -> ujson.Arr.from(blocks))).render() + "\n"

  /** The events in `out`, the output of agy's `--output-format stream-json`. */
  def agyEvents(out: Stdout): Vector[ujson.Value] = out.unwrap.linesIterator.toVector.flatMap(Json.read)

  /** The conversation of agy's answer in `out`: the `init` event and the `result` event
    * have its ID.
    */
  def agyConversation(out: Stdout): Option[AgyConversation] =
    agyEvents(out)
      .flatMap(e => e.at("conversation_id").orElse(e.at("result", "conversation_id")).flatMap(_.strOpt))
      .headOption
      .map(AgyConversation(_))

  /** Removes the conversation that `asked` kept for its answer in `out`. agy has no flag
    * that keeps it from saving one. Only with its ID: `agy conversations clean` without
    * one removes all conversations of the user. A failure only gives a warning.
    */
  def forget(config: Config, asked: Asked, out: Stdout): IO[Unit] = asked.protocol match
    case Protocol.Print => IO.unit

    case Protocol.AgyStreamJson =>
      agyConversation(out) match
        case None => warn(msg"${asked.name} gave no conversation ID, thus its saved conversation stays.")

        case Some(id) =>
          // Its output is the list of what it removes: not the answer.
          val proc = os.proc(asked.program.toString, "conversations", "clean", "--yes", id.unwrap)

          Proc
            .status(proc, config.directory, stdout = Proc.devNull, env = asked.env)
            .timeout(config.timeout.duration)
            .attempt
            .flatMap {
              case Right(status) if status.isSuccess => IO.unit
              case Right(status) => warn(msg"could not remove the conversation $id of ${asked.name} ($status).")
              case Left(e)       => warn(msg"could not remove the conversation $id of ${asked.name}: $e.")
            }

  /** The answer in `out`, the output of an agent that `protocol` asks, or why there is
    * none.
    */
  def answerOf(protocol: Protocol, out: Stdout): Either[Message, AgentReply] =
    val text = protocol match
      case Protocol.Print => Right(out.unwrap)

      case Protocol.AgyStreamJson =>
        val result = agyEvents(out)
          .filter(_.at("event").flatMap(_.strOpt).contains("result"))
          .lastOption
          .flatMap(_.at("result"))

        result.toRight(msg"no result event.").flatMap(r =>
          r.at("status").flatMap(_.strOpt) match
            case Some("SUCCESS") => r.at("response").flatMap(_.strOpt).toRight(msg"a result without a response.")
            case Some(status)    => Left(msg"the status $status (${r.at("error").flatMap(_.strOpt).getOrElse("")}).")
            case None            => Left(msg"a result without a status.")
        )

    text.map(_.trim).flatMap(t => if t.isEmpty then Left(msg"an empty answer.") else Right(AgentReply(t)))

  /** The answer of `asked`, or None after a warning that says why. */
  def ask(config: Config, asked: Asked, prompt: Prompt, input: Stdout): IO[Option[AgentReply]] =
    val args = asked.args.map(_.unwrap)

    val (proc, stdin) = asked.protocol match
      case Protocol.Print         => (os.proc(asked.program.toString, args, prompt.unwrap), input.unwrap)
      case Protocol.AgyStreamJson => (os.proc(asked.program.toString, args), agyMessage(prompt, input))

    Console[IO].errorln(show"Asking ${asked.name}...") *>
      Proc
        .output(proc, config.directory, stdin = stdin, env = asked.env)
        .timeout(config.timeout.duration)
        .attempt
        .flatMap {
          case Right((status, out)) if status.isSuccess =>
            forget(config, asked, out) *> (answerOf(asked.protocol, out) match
              case Right(reply) => IO.pure(Some(reply))
              case Left(why)    => warn(msg"${asked.name} gave no answer: $why").as(None))

          case Right((status, out)) =>
            forget(config, asked, out) *> warn(msg"${asked.name} exited with $status.").as(None)

          case Left(_: TimeoutException) =>
            warn(msg"${asked.name} did not answer in ${config.timeout} seconds.").as(None)

          case Left(e) => warn(msg"could not run ${asked.name}: $e.").as(None)
        }

  /** The answer of the first of `agents` that answers. */
  def firstReply(config: Config, agents: Vector[Asked], prompt: Prompt, input: Stdout): IO[Option[AgentReply]] =
    agents.foldLeft(IO.pure(none[AgentReply]))((before, asked) =>
      before.flatMap {
        case Some(reply) => IO.pure(Some(reply))
        case None        => ask(config, asked, prompt, input)
      }
    )

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val WithSettings(config, args) = Service.parseWithSettings(readConfig, commandFor, cliArgs).await
    val agents = chosen(config, args.pick).orFail.await
    val input = IO.blocking(Stdout(String(System.in.readAllBytes(), "UTF-8"))).liftToScript.await
    IO.blocking(os.makeDir.all(config.directory)).liftToScript.await
    val reply = firstReply(config, agents, args.prompt, input).liftToScript.await
    val answer = reply.toRight(msg"No agent answered (${agents.map(_.name).mkString_(", ")}).").orFail.await
    Output.plain.println(answer).liftToScript.await
    ExitCode.Success
  }
