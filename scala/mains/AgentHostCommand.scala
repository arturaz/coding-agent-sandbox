// agent-host-command (nix/module/host-commands.nix): runs a command for a coding
// agent in the sandbox, outside the sandbox, but only a command of its list (`commands`)
// with arguments that its rule allows. Thus the agent can see the system (systemctl
// status, journalctl, ps, ...) but not change it. agent-sandbox runs it one time for
// each command (`HostCommands` in agent-sandbox).
//
// The request on its input: the command's name, then its arguments, each followed by a
// NUL byte. The answer on its output: the exit status on the first line, then the
// output of the command (its stdout and stderr together), then the notes of
// agent-host-command (a refusal, a timeout, an output that is too long). The command
// runs to its end before the answer starts, at most `timeout`, and its output is at
// most `outputLimit` bytes.
// See docs/agent-sandbox.md.
package agentsandbox.host_command

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** What a command of the list can do.
  *
  * @param program
  *   the program that runs outside the sandbox: the first of these paths that exists.
  *   Each Linux system keeps systemd's programs in another directory.
  * @param fixedArgs
  *   the arguments before the agent's (`--no-pager`).
  * @param verbs
  *   when set, the agent's first argument must be one of these (systemctl's `status`).
  *   None: any first argument, or none.
  * @param options
  *   the options without a value that the agent can give, by their exact form (`--user`,
  *   `-a`, `-br`). No getopt prefix abbreviations.
  * @param valueOptions
  *   the options with a value that the agent can give (`--output`, `-o`), by their exact
  *   form. With `=value` or an attached short-option value (`-n50`), the value stays in
  *   the same word. Otherwise, the next word is the value only when it does not start
  *   with `-`.
  * @param positional
  *   whether the agent can give arguments that are not options (and not their values,
  *   and not the verb). ps reads such words as BSD options, and its `e` shows the
  *   environment of the processes. macOS's `log show` reads such a word as the path of
  *   a log archive.
  * @param endOfOptions
  *   how the program reads the agent's arguments after the verb.
  */
final case class Rule(
    program: Vector[os.Path],
    fixedArgs: Vector[CliWord],
    verbs: Option[Vector[CliWord]],
    options: Vector[CliWord],
    valueOptions: Vector[CliWord],
    positional: Boolean,
    endOfOptions: AfterVerb
) derives upickle.default.Reader:

  /** The arguments of the program after `fixedArgs`: the agent's `args`, with `--`
    * after the verb (before all of them, without `verbs`) for [[AfterVerb.EndOfOptions]].
    */
  def programArgs(args: Vector[CliWord]): Vector[CliWord] = endOfOptions match
    case AfterVerb.AsGiven => args

    case AfterVerb.EndOfOptions =>
      val (verb, rest) = args.splitAt(if verbs.isDefined then 1 else 0)
      verb ++ Vector(CliWord("--")) ++ rest

/** How the program reads the agent's arguments after the verb. */
enum AfterVerb:
  /** As they are: an argument with a dash is an option. */
  case AsGiven

  /** After `--`: as arguments, not as options. ssh reads options also after the host,
    * and `-o ProxyCommand=...` would run a command outside the sandbox.
    */
  case EndOfOptions

object AfterVerb:
  /** The rule's `endOfOptions` (host-commands.nix): true for [[EndOfOptions]]. */
  given upickle.default.Reader[AfterVerb] =
    upickle.default.reader[Boolean].map(ended => if ended then EndOfOptions else AsGiven)

object Rule:
  given upickle.default.Reader[Map[CommandName, Rule]] =
    upickle.default.reader[Map[String, Rule]].map(_.map((name, rule) => CommandName(name) -> rule))

/** The settings nix/module/sandbox.nix writes.
  *
  * @param commands
  *   the commands that the agent can run, by the name that it types.
  * @param timeout
  *   how long a command can run. Then it stops, and the agent gets its output until then.
  * @param outputLimit
  *   the most bytes of output that the agent gets. Then the command stops.
  * @param shell
  *   a POSIX shell (dash). Its `ulimit -f` limits the size of the output, on Linux and
  *   on macOS.
  */
final case class Config(commands: Map[CommandName, Rule], timeout: Seconds, outputLimit: Bytes, shell: os.Path)
    derives upickle.default.Reader

/** A request: the command's name and the agent's arguments. */
final case class Request(name: CommandName, args: Vector[CliWord])

/** What the agent gets.
  *
  * @param notes
  *   agent-host-command's own lines after the output. Empty when the command ran in its
  *   limits.
  */
final case class Answer(status: ExitStatus, output: Stdout, notes: Vector[Message])

object Main:
  val name: CommandName = CommandName("agent-host-command")

  val command = Service.configCommand(name, Help("Run a command of a coding agent in the sandbox outside it, if its rule allows it."))

  /** The status of a command that agent-host-command refused, as bash's for a command
    * that cannot run.
    */
  val refused: ExitStatus = ExitStatus(126)

  /** The status of a command that ran longer than its time, as timeout(1)'s. */
  val timedOut: ExitStatus = ExitStatus(124)

  /** The most bytes of a request. agent-host-command refuses a longer one. */
  val requestLimit: Int = 65536

  /** The request in `bytes`: words, each followed by a NUL byte. */
  def parseRequest(bytes: Array[Byte]): Either[Message, Request] =
    val text = String(bytes, "UTF-8")
    if bytes.length > requestLimit then Left(msg"The request is longer than $requestLimit bytes.")
    else if !text.endsWith("\u0000") then Left(msg"The request does not end with a NUL byte.")
    else
      text.dropRight(1).split("\u0000", -1).toVector match
        case name +: args if name.nonEmpty => Right(Request(CommandName(name), args.map(CliWord(_))))
        case _ => Left(msg"The request has no command.")

  /** Whether an allowed option consumes the next word as its value. */
  enum ValueMode:
    case NoValue, NextArg

  /** Whether a short-option group (`-al`, `-n50`, `-eo`) uses only allowed options.
    * Returns `Some(ValueMode.NextArg)` when the last option takes the next word as its
    * value, `Some(ValueMode.NoValue)` when it does not (or the value is attached), and
    * `None` when a letter is not allowed.
    */
  def checkShortGroup(rule: Rule, chars: List[Char]): Option[ValueMode] = chars match
    case Nil => Some(ValueMode.NoValue)

    case c :: rest =>
      val flag = CliWord(show"-$c")
      if rule.options.contains(flag) then checkShortGroup(rule, rest)
      else if rule.valueOptions.contains(flag) then Some(if rest.isEmpty then ValueMode.NextArg else ValueMode.NoValue)
      else None

  /** Checks `args` after the verb against `rule`'s option allowlist and `positional`. */
  def checkArgs(name: CommandName, rule: Rule, args: List[CliWord], mode: AfterVerb): Either[Message, Unit] =
    args match
      case Nil => Right(())

      case word :: rest =>
        val w = word.unwrap
        if mode == AfterVerb.EndOfOptions then
          if !rule.positional then Left(msg"$name: in the sandbox, $word is not allowed: give only options (with a dash).")
          else Right(())
        else if w == "--" then checkArgs(name, rule, rest, AfterVerb.EndOfOptions)
        else if w.startsWith("-") && w != "-" then
          val optName = w.takeWhile(_ != '=')
          val hasEquals = w.contains('=')
          val valueMode: Option[ValueMode] =
            if !hasEquals && rule.options.contains(word) then Some(ValueMode.NoValue)
            else if rule.valueOptions.contains(CliWord(optName)) then
              Some(if hasEquals then ValueMode.NoValue else ValueMode.NextArg)
            else if !w.startsWith("--") && !hasEquals then checkShortGroup(rule, w.drop(1).toList)
            else None
          valueMode match
            case None => Left(msg"$name: the option $word is not allowed in the sandbox.")

            case Some(takes) =>
              // Never skip a word that starts with `-`: an option with an optional
              // argument (such as `journalctl -b`) does not consume it, so the program
              // would read that word as an option.
              val nextRest =
                if takes == ValueMode.NextArg && rest.headOption.exists(next => !next.unwrap.startsWith("-")) then rest.drop(1)
                else rest
              checkArgs(name, rule, nextRest, AfterVerb.AsGiven)
        else if !rule.positional then Left(msg"$name: in the sandbox, $word is not allowed: give only options (with a dash).")
        else checkArgs(name, rule, rest, AfterVerb.AsGiven)

  /** Whether `rule` allows `args`. */
  def check(name: CommandName, rule: Rule, args: Vector[CliWord]): Either[Message, Unit] =
    val verbOk = rule.verbs.forall(verbs => args.headOption.exists(verbs.contains))
    if !verbOk then
      val verbs = rule.verbs.toVector.flatten.map(_.unwrap).mkString(", ")
      Left(msg"$name: in the sandbox, its first argument must be one of: $verbs.")
    else
      val rest = args.toList.drop(if rule.verbs.isDefined then 1 else 0)
      checkArgs(name, rule, rest, rule.endOfOptions)

  /** Runs `program` (of `rule`) with `args`, with its output into a temporary file. */
  def run(config: Config, name: CommandName, program: os.Path, rule: Rule, args: Vector[CliWord]): IO[Answer] =
    IO.blocking(os.temp(prefix = "agent-host-command-", perms = "rw-------"))
      .bracket { file =>
        // The file size limit of `ulimit -f`, in blocks of 512 bytes (POSIX): a write
        // past it stops the command (SIGXFSZ).
        val blocks = (config.outputLimit.unwrap + 511) / 512
        val limit = blocks * 512
        val proc = os.proc(
          config.shell,
          "-c",
          "ulimit -f \"$1\" && shift && exec \"$@\"",
          "agent-host-command",
          show"$blocks",
          program,
          rule.fixedArgs.map(_.unwrap),
          rule.programArgs(args).map(_.unwrap)
        )
        val out = os.PathAppendRedirect(file)
        Proc
          .status(proc, os.root, stdout = out, stderr = out)
          .map(_.some)
          .timeoutTo(config.timeout.duration, IO.pure(None))
          .flatMap { status =>
            IO.blocking((os.read(file), os.size(file))).map { (text, size) =>
              val tooLong = Option.when(size >= limit)(
                msg"$name: the output is longer than $limit bytes. Thus the command stopped, and the rest is not here."
              )
              val tooSlow = Option.when(status.isEmpty)(
                msg"$name: the command ran longer than ${config.timeout} seconds. Thus it stopped."
              )
              Answer(status.getOrElse(timedOut), Stdout(text), tooSlow.toVector ++ tooLong)
            }
          }
      }(file => IO.blocking(os.remove(file)).void)

  /** The answer's text: see the header of this file. */
  def render(answer: Answer): String =
    val output = answer.output.unwrap
    val separator = if output.isEmpty || output.endsWith("\n") || answer.notes.isEmpty then "" else "\n"
    show"${answer.status}\n" + output + separator + answer.notes.map(n => show"$n\n").mkString

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseConfig[Config](command, cliArgs).await
    val bytes = IO.blocking(System.in.readNBytes(requestLimit + 1)).liftToScript.await
    val allowed = for
      request <- parseRequest(bytes)
      rule <- config.commands.get(request.name).toRight(msg"${request.name} is not a command of the sandbox.")
      _ <- check(request.name, rule, request.args)
    yield (request, rule)
    val answer = allowed match
      case Left(reason) => Answer(refused, Stdout(""), Vector(reason))
      case Right((request, rule)) =>
        Files.existing(rule.program).liftToScript.await.headOption match
          case Some(program) => run(config, request.name, program, rule, request.args).liftToScript.await

          case None =>
            Answer(refused, Stdout(""), Vector(msg"${request.name}: this system has none of ${rule.program.mkString(", ")}."))
    Output.plain.print(render(answer)).liftToScript.await
    ExitCode.Success
  }
