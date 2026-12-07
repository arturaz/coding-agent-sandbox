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
//
// With `remote`, it runs `ssh <host> <command> [<argument>...]` on a host of
// `--ssh-ro-linux` or `--ssh-ro-macos` (`RemoteSsh.hostsEnvVar`, from agent-sandbox).
// A deny rule (`SshRule`: the Nix settings, the saved answers, the answers of the
// session) refuses it. A read-only command of the host's system (`RemoteRules`) runs
// without a question, and so does a command that an allow rule covers. Else
// `SshDialog` asks the user. ssh gets the command and each argument in single quotes
// (`CommandLine.ofAllQuoted`): the host's shell runs the words as they are.
// See docs/agent-sandbox.md.
package agentsandbox.host_command

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** What a command of the list can do with its arguments (`argOptions` in
  * host-commands.nix).
  *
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
final case class ArgRule(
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

/** A command of the list on this machine.
  *
  * @param program
  *   the program that runs outside the sandbox: the first of these paths that exists.
  *   Each Linux system keeps systemd's programs in another directory.
  */
final case class Rule(program: Vector[os.Path], args: ArgRule)

object Rule:
  /** The program and the rule of the arguments are in one JSON object. */
  given upickle.default.Reader[Rule] = upickle.default.reader[ujson.Value].map(json =>
    Rule(upickle.default.read[Vector[os.Path]](json("program")), upickle.default.read[ArgRule](json))
  )

/** The commands of a list, by the name that the agent types. */
given namedReader[A](using upickle.default.Reader[A]): upickle.default.Reader[Map[CommandName, A]] =
  upickle.default.reader[Map[String, A]].map(_.map((name, value) => CommandName(name) -> value))

/** The read-only commands of each system of a remote host (`remoteSystemCommands` in
  * host-commands.nix). The host finds the program on its own PATH.
  */
final case class RemoteRules(linux: Map[CommandName, ArgRule], darwin: Map[CommandName, ArgRule])
    derives upickle.default.Reader:
  def of(platform: RemotePlatform): Map[CommandName, ArgRule] = platform match
    case RemotePlatform.Linux => linux

    case RemotePlatform.Macos => darwin

/** The dialog that asks the user about a command that no rule decides.
  *
  * @param program
  *   It asks the user. Its arguments: the seconds that it waits, the title, the text.
  *   It prints a word of `SshAnswer`. Anything else denies.
  * @param pathEditor
  *   It asks for the rule of "Always allow". Its arguments: the seconds that it waits,
  *   the title, the text, the text to start with. It prints the rule: the host (or
  *   `*`), the command and its arguments. No output: the user did not give one.
  * @param timeout
  *   How long each waits for the user.
  */
final case class SshDialog(program: os.Path, pathEditor: os.Path, timeout: Seconds) derives upickle.default.Reader

/** The rules of the commands on remote hosts (`approvals.ssh` in approvals.nix).
  *
  * @param name
  *   The command of the sandbox (`claude`, `agent-shell-claude`), for the dialog.
  * @param instance
  *   The agent and profile (`claude`, `claude-work`): the saved rules are its own.
  * @param rules
  *   The rules of the Nix settings.
  * @param saved
  *   The file with the rules that the answers "Always deny" and "Always allow" add.
  *   Outside the sandbox: the agent cannot change it.
  * @param dialog
  *   None: a command that no rule decides fails (`approvals.ssh.enable` is false).
  */
final case class SshApproval(
    name: CommandName,
    instance: CommandName,
    rules: Vector[SshRule],
    saved: os.Path,
    dialog: Option[SshDialog]
) derives upickle.default.Reader

/** `ssh <host> <command>` on the hosts of `--ssh-ro-linux` and `--ssh-ro-macos`.
  *
  * @param ssh
  *   ssh's program. It uses the user's ssh settings and ssh agent, with
  *   `RemoteSsh.safeOptions`.
  */
final case class Remote(ssh: os.Path, rules: RemoteRules, approval: SshApproval) derives upickle.default.Reader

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
  * @param remote
  *   None: no `ssh` to the hosts of `--ssh-ro-linux` and `--ssh-ro-macos`. Some: this
  *   agent-host-command runs only that (`commands` is empty).
  */
final case class Config(
    commands: Map[CommandName, Rule],
    timeout: Seconds,
    outputLimit: Bytes,
    shell: os.Path,
    remote: Option[Remote]
) derives upickle.default.Reader

/** A request: the command's name and the agent's arguments. */
final case class Request(name: CommandName, args: Vector[CliWord])

/** A command on a remote host that the request asks for: `ssh <host> <command>
  * [<argument>...]`.
  */
final case class RemoteCall(host: RemoteHost, command: RemoteCommandName, args: Vector[CliWord]):
  /** The command and its arguments, as the agent gave them. */
  def words: Vector[CliWord] = CliWord(command.unwrap) +: args

/** What agent-host-command does with a command on a remote host. */
enum Verdict:
  /** Runs `words` (the command, then its arguments) on the host.
    *
    * @param notes
    *   Lines after the output, for example why an answer for the session was not
    *   kept.
    */
  case Run(words: Vector[CliWord], notes: Vector[Message])

  case Refuse(why: Message)

/** The answer of the user, with the word that the dialog prints. */
enum SshAnswer(val word: String):
  /** Only this command. */
  case Deny extends SshAnswer("deny")

  /** This command on this host, until the session ends. */
  case DenySession extends SshAnswer("deny-session")

  /** This command on this host, also in the later sessions of this agent and profile. */
  case DenyAlways extends SshAnswer("deny-always")

  case AllowOnce extends SshAnswer("allow-once")

  /** This command on this host, until the session ends. */
  case AllowSession extends SshAnswer("allow-session")

  /** The rule of the editor, also in the later sessions of this agent and profile. */
  case AllowAlways extends SshAnswer("allow-always")

/** What agent-host-command needs for a command on a remote host, besides `Remote`.
  *
  * @param hosts
  *   The hosts of the session (`RemoteSsh.hostsEnvVar`).
  * @param sessionRules
  *   The file of the answers "for this session" (`RemoteSsh.sessionRulesEnvVar`).
  *   None: such an answer applies to this command only.
  */
final case class RemoteSession(hosts: Vector[RemoteHost], sessionRules: Option[os.Path])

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
  def checkShortGroup(rule: ArgRule, chars: List[Char]): Option[ValueMode] = chars match
    case Nil => Some(ValueMode.NoValue)

    case c :: rest =>
      val flag = CliWord(show"-$c")
      if rule.options.contains(flag) then checkShortGroup(rule, rest)
      else if rule.valueOptions.contains(flag) then Some(if rest.isEmpty then ValueMode.NextArg else ValueMode.NoValue)
      else None

  /** Checks `args` after the verb against `rule`'s option allowlist and `positional`. */
  def checkArgs(name: CommandName, rule: ArgRule, args: List[CliWord], mode: AfterVerb): Either[Message, Unit] =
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
  def check(name: CommandName, rule: ArgRule, args: Vector[CliWord]): Either[Message, Unit] =
    val verbOk = rule.verbs.forall(verbs => args.headOption.exists(verbs.contains))
    if !verbOk then
      val verbs = rule.verbs.toVector.flatten.map(_.unwrap).mkString(", ")
      Left(msg"$name: in the sandbox, its first argument must be one of: $verbs.")
    else
      val rest = args.toList.drop(if rule.verbs.isDefined then 1 else 0)
      checkArgs(name, rule, rest, rule.endOfOptions)

  /** Runs `words` (the program first), with its output into a temporary file. */
  def run(config: Config, name: CommandName, words: Vector[CliWord]): IO[Answer] =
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
          words.map(_.unwrap)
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

  /** The answer to a command of the list on this machine. */
  def local(config: Config, request: Request): IO[Answer] =
    val allowed = for
      rule <- config.commands.get(request.name).toRight(msg"${request.name} is not a command of the sandbox.")
      _ <- check(request.name, rule.args, request.args)
    yield rule
    allowed match
      case Left(reason) => IO.pure(Answer(refused, Stdout(""), Vector(reason)))

      case Right(rule) =>
        Files.existing(rule.program).flatMap(found =>
          found.headOption match
            case Some(program) =>
              val words = CliWord.of(program) ++ rule.args.fixedArgs ++ rule.args.programArgs(request.args)
              run(config, request.name, words)

            case None =>
              IO.pure(Answer(refused, Stdout(""), Vector(msg"${request.name}: this system has none of ${rule.program.mkString(", ")}.")))
        )

  /** The name that the agent types for a command on a remote host. */
  val ssh: CommandName = CommandName("ssh")

  /** The command on a remote host of `request`: `ssh <host> <command> [<argument>...]`,
    * with a host of `hosts`. The agent gives the command and each argument as a word
    * of its own: one text with spaces (`ssh host "systemctl status x"`) is not the name
    * of a command.
    */
  def parseRemote(request: Request, hosts: Vector[RemoteHost]): Either[Message, RemoteCall] =
    val known = hosts.map(_.host.unwrap).mkString(", ")
    request.args match
      case _ if request.name != ssh => Left(msg"${request.name} is not a command of the sandbox.")

      case _ if request.args.exists(_.unwrap.exists(_.isControl)) =>
        Left(msg"$ssh: an argument has a control character (for example, a new line). The sandbox does not send it to the host.")

      case host +: command +: args =>
        for
          remote <- hosts
            .find(_.host.unwrap == host.unwrap)
            .toRight(msg"$ssh: $host is not a host of --ssh-ro-linux or --ssh-ro-macos of this session (the hosts: $known).")
          name <- RemoteCommandName
            .parse(command.unwrap)
            .leftMap(_ =>
              msg"$ssh: $command is not the name of a command. Give the command and each argument as a word of its own: `ssh ${host} systemctl status <unit>`, not `ssh ${host} 'systemctl status <unit>'`."
            )
        yield RemoteCall(remote, name, args)

      case _ => Left(msg"$ssh: give a host and a command: `ssh <host> <command> [<argument>...]` (the hosts: $known).")

  /** The read-only command of `call`, with its fixed arguments, when the rules of the
    * host's system allow it. Else why not.
    */
  def readOnly(remote: Remote, call: RemoteCall): Either[Message, Vector[CliWord]] =
    val name = CommandName(call.command.unwrap)
    for
      rule <- remote.rules
        .of(call.host.platform)
        .get(name)
        .toRight(msg"$ssh: ${call.command} is not a read-only command of ${call.host.platform}.")
      _ <- check(name, rule, call.args)
    yield CliWord(call.command.unwrap) +: (rule.fixedArgs ++ rule.programArgs(call.args))

  /** The rule that covers only `call` on its host. */
  def exactRule(answer: RuleAnswer, call: RemoteCall): SshRule =
    SshRule(answer, SshHosts.Only(call.host.host), SshPattern(call.command, call.args.map(PatternWord.Literal(_))))

  /** Whether the line of [[exactRule]] covers only `call`: a word `*` or `**` of the
    * agent's would be a wildcard in the saved line.
    */
  def exactlySaved(call: RemoteCall): Boolean = !call.args.exists(a => a.unwrap == "*" || a.unwrap == "**")

  /** The first word of `dialog`'s output. Unknown words deny. */
  def dialogAnswer(output: Stdout): SshAnswer =
    output.unwrap.linesIterator
      .nextOption()
      .map(_.trim)
      .flatMap(word => SshAnswer.values.find(_.word == word))
      .getOrElse(SshAnswer.Deny)

  /** Asks the user about `call`. A dialog that fails denies. */
  def ask(approval: SshApproval, dialog: SshDialog, call: RemoteCall): IO[SshAnswer] =
    val host = call.host.host
    val title = show"${approval.name}: ssh $host"
    val body = show"""The agent asks to run this command on $host, as your user there:
                     |
                     |${CommandLine.of(call.words.map(_.unwrap))}
                     |
                     |It is not a read-only command of the sandbox, and it can change $host or send data from it. "Allow once" runs only this command. The answers for this session cover this command on $host until the session ends. "Always" applies to all sessions of ${approval.instance}. "Always allow" then asks for the rule: you can change the arguments to * (any one word) or ** (at the end: any words), and the host to * (all hosts).""".stripMargin
    Proc
      .output(os.proc(dialog.program, dialog.timeout.unwrap.toString, title, body), os.root, stdin = os.Pipe)
      .map((status, out) => if status.isSuccess then dialogAnswer(out) else SshAnswer.Deny)
      .handleError(_ => SshAnswer.Deny)

  /** Asks the user for the rule of "Always allow" for `call`. None: no rule. */
  def askRule(approval: SshApproval, dialog: SshDialog, call: RemoteCall): IO[Either[Message, SshRule]] =
    val host = call.host.host
    val start = SshRule.editorText(host, call.command, call.args)
    val title = show"${approval.name}: always allow on $host"
    val body = show"The rule that you always allow, in all sessions of ${approval.instance}: the host (or * for all hosts), the command, then its arguments. * is any one word, and ** (only at the end) is any words. The rule must cover the agent's command."
    Proc
      .output(os.proc(dialog.pathEditor, dialog.timeout.unwrap.toString, title, body, start.unwrap), os.root, stdin = os.Pipe)
      .map((status, out) =>
        if !status.isSuccess || out.unwrap.trim.isEmpty then Left(msg"$ssh: the user gave no rule. Thus the command did not run.")
        else SshRule.fromEditor(CommandLine(out.unwrap.trim), host, call.command, call.args)
      )
      .handleError(_ => Left(msg"$ssh: the editor of the rule failed. Thus the command did not run."))

  /** Saves `rule` in `file`, and gives a note when that fails. */
  def keep(file: os.Path, rule: SshRule): IO[Vector[Message]] =
    SshRule
      .save(file, rule)
      .as(Vector.empty[Message])
      .handleError(e => Vector(msg"$ssh: the answer is not saved in $file: ${String.valueOf(e.getMessage)}."))

  /** Saves the answer `answer` for the session: in `session.sessionRules`, when the line
    * covers only `call`. Else it gives a note: the answer covers only this command.
    */
  def keepForSession(session: RemoteSession, answer: RuleAnswer, call: RemoteCall): IO[Vector[Message]] =
    session.sessionRules match
      case Some(file) if exactlySaved(call) => keep(file, exactRule(answer, call))

      case Some(_) | None => IO.pure(Vector(msg"$ssh: the answer for the session covers only this command."))

  /** What the user's answer to `call` does. */
  def answered(remote: Remote, dialog: SshDialog, session: RemoteSession, call: RemoteCall): IO[Verdict] =
    val approval = remote.approval
    val host = call.host.host
    ask(approval, dialog, call).flatMap {
      case SshAnswer.Deny => IO.pure(Verdict.Refuse(msg"$ssh: the user denied this command on $host."))

      case SshAnswer.DenySession =>
        keepForSession(session, RuleAnswer.Deny, call).as(
          Verdict.Refuse(msg"$ssh: the user denied this command on $host for this session.")
        )

      case SshAnswer.DenyAlways =>
        keep(approval.saved, exactRule(RuleAnswer.Deny, call)).as(
          Verdict.Refuse(msg"$ssh: the user always denies this command on $host.")
        )

      case SshAnswer.AllowOnce => IO.pure(Verdict.Run(call.words, Vector.empty))

      case SshAnswer.AllowSession => keepForSession(session, RuleAnswer.Allow, call).map(Verdict.Run(call.words, _))

      case SshAnswer.AllowAlways =>
        askRule(approval, dialog, call).flatMap {
          case Left(why) => IO.pure(Verdict.Refuse(why))

          case Right(rule) => keep(approval.saved, rule).map(Verdict.Run(call.words, _))
        }
    }

  /** The rules of the Nix settings, of the saved answers and of the session. */
  def rules(approval: SshApproval, session: RemoteSession): IO[Vector[SshRule]] =
    (SshRule.readFile(approval.saved), session.sessionRules.traverse(SshRule.readFile).map(_.toVector.flatten))
      .mapN(approval.rules ++ _ ++ _)

  /** What agent-host-command does with `call`: see the header of this file. One dialog
    * at a time: the lock serializes them, and after it, the rules can have an answer of
    * the dialog before.
    */
  def decide(remote: Remote, session: RemoteSession, call: RemoteCall): IO[Verdict] =
    val approval = remote.approval
    val host = call.host.host
    def byRules(all: Vector[SshRule]): Option[Verdict] =
      SshRule.decide(all, host, call.command, call.args) match
        case Some(RuleAnswer.Deny) => Some(Verdict.Refuse(msg"$ssh: a rule of programs.agent-sandbox.approvals.ssh denies this command on $host."))

        case decided =>
          readOnly(remote, call) match
            case Right(words) => Some(Verdict.Run(words, Vector.empty))

            case Left(_) =>
              decided match
                case Some(RuleAnswer.Allow) => Some(Verdict.Run(call.words, Vector.empty))

                case Some(RuleAnswer.Deny) | None => None
    rules(approval, session).flatMap(all =>
      byRules(all) match
        case Some(verdict) => IO.pure(verdict)

        case None =>
          approval.dialog match
            case None =>
              IO.pure(Verdict.Refuse(readOnly(remote, call).left.getOrElse(msg"$ssh: no rule allows this command.") + " No rule allows it, and the dialog is off (programs.agent-sandbox.approvals.ssh.enable)."))

            case Some(dialog) =>
              Files.exclusiveLock(approval.saved / os.up / "ssh-approve.lock").use(_ =>
                rules(approval, session).flatMap(again =>
                  byRules(again) match
                    case Some(verdict) => IO.pure(verdict)

                    case None => answered(remote, dialog, session, call)
                )
              )
    )

  /** The answer to a request for a command on a remote host. */
  def remoteAnswer(config: Config, remote: Remote, request: Request): IO[Answer] = async[IO] {
    val hosts = RemoteSsh.fromEnv.await
    val sessionRules = IO(sys.env.get(RemoteSsh.sessionRulesEnvVar.unwrap).filter(_.startsWith("/")).map(os.Path(_))).await
    val call = hosts.flatMap(parseRemote(request, _))
    call match
      case Left(why) => Answer(refused, Stdout(""), Vector(why))

      case Right(c) =>
        decide(remote, RemoteSession(hosts.getOrElse(Vector.empty), sessionRules), c).await match
          case Verdict.Refuse(why) => Answer(refused, Stdout(""), Vector(why))

          case Verdict.Run(words, notes) =>
            val command = RemoteSsh.sshWords(remote.ssh, c.host.host, CommandLine.ofAllQuoted(words))
            val answer = run(config, ssh, command).await
            answer.copy(notes = notes ++ answer.notes)
  }

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    val bytes = IO.blocking(System.in.readNBytes(requestLimit + 1)).liftToScript.await
    val answer = (parseRequest(bytes), config.remote) match
      case (Left(reason), _) => Answer(refused, Stdout(""), Vector(reason))

      case (Right(request), Some(remote)) => remoteAnswer(config, remote, request).liftToScript.await

      case (Right(request), None) => local(config, request).liftToScript.await
    Output.plain.print(render(answer)).liftToScript.await
    ExitCode.Success
  }
