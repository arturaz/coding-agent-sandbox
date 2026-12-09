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
// `--ssh-linux` or `--ssh-macos` (`RemoteSsh.fromEnv`, from agent-sandbox).
// A deny rule (`SshRule`: the Nix settings, the saved answers, the answers of the
// session) refuses it. A read-only command of the host's system (`RemoteRules`) runs
// without a question, and so does a command that an allow rule covers. Else
// `SshDialog` asks the user. ssh gets the command and each argument in single quotes
// (`CommandLine.ofAllQuoted`): the host's shell runs the words as they are.
//
// With `scp`, it lets through one copy with scp to or from a host of scp
// (`RemoteSsh.scpFromEnv`, from agent-sandbox). Its input is the request of agent-scp-ssh
// (`ScpRequest`, one line), then SFTP's packets. A deny rule (`ScpRule`) refuses the
// copy, an allow rule lets it through, and else the dialog of ssh asks the user. Never
// without a rule or the user. Then it answers `OK` (`StreamHandoff`), starts the SFTP
// server of the host (`ssh -s <host> sftp`), and lets through only the packets of this
// copy (`SftpProxy`, `SftpFilter`).
// See docs/agent-sandbox.md.
package agentsandbox.host_command

import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given
import scodec.bits.ByteVector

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

/** The rules of the commands on remote hosts (`approvals.ssh` in approvals.nix), or of
  * the copies with scp (`approvals.scp`): `SshRule` or `ScpRule`.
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
  *   None: a command or a copy that no rule decides fails (`approvals.ssh.enable` is
  *   false).
  */
final case class RemoteApproval[R](
    name: CommandName,
    instance: CommandName,
    rules: Vector[R],
    saved: os.Path,
    dialog: Option[SshDialog]
) derives upickle.default.Reader

/** `ssh <host> <command>` on the hosts of `--ssh-linux` and `--ssh-macos`.
  *
  * @param ssh
  *   ssh's program. It uses the user's ssh settings and ssh agent, with
  *   `RemoteSsh.safeOptions`.
  */
final case class Remote(ssh: os.Path, rules: RemoteRules, approval: RemoteApproval[SshRule])
    derives upickle.default.Reader

/** Copies with scp to and from the hosts of scp.
  *
  * @param ssh
  *   ssh's program, which starts the SFTP server of the host, with
  *   `RemoteSsh.safeOptions`.
  */
final case class ScpCopy(ssh: os.Path, approval: RemoteApproval[ScpRule]) derives upickle.default.Reader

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
  *   None: no `ssh` to the hosts of `--ssh-linux` and `--ssh-macos`. Some: this
  *   agent-host-command runs only that (`commands` is empty).
  * @param scp
  *   None: no copies with scp. Some: this agent-host-command lets through only one copy
  *   (`commands` is empty, `remote` is None).
  */
final case class Config(
    commands: Map[CommandName, Rule],
    timeout: Seconds,
    outputLimit: Bytes,
    shell: os.Path,
    remote: Option[Remote],
    scp: Option[ScpCopy]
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
  *   The hosts of `--ssh-linux` and `--ssh-macos` of the session (`RemoteSsh.fromEnv`).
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
      _ <- ArgRule.check(request.name, rule.args, request.args)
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
            .toRight(msg"$ssh: $host is not a host of --ssh-linux or --ssh-macos of this session (the hosts: $known).")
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
      _ <- ArgRule.check(name, rule, call.args)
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

  /** Asks the user with `dialog`. A dialog that fails denies. */
  def askDialog(dialog: SshDialog, title: String, body: String): IO[SshAnswer] =
    Proc
      .output(os.proc(dialog.program, dialog.timeout.unwrap.toString, title, body), os.root, stdin = os.Pipe)
      .map((status, out) => if status.isSuccess then dialogAnswer(out) else SshAnswer.Deny)
      .handleError(_ => SshAnswer.Deny)

  /** Asks the user for the rule of "Always allow", with `start` in the editor. Left:
    * the user gave no rule, or the editor failed.
    */
  def askEditor(dialog: SshDialog, title: String, body: String, start: CommandLine, what: CommandName): IO[Either[Message, CommandLine]] =
    Proc
      .output(os.proc(dialog.pathEditor, dialog.timeout.unwrap.toString, title, body, start.unwrap), os.root, stdin = os.Pipe)
      .map((status, out) =>
        if !status.isSuccess || out.unwrap.trim.isEmpty then Left(msg"$what: the user gave no rule. Thus it did not run.")
        else Right(CommandLine(out.unwrap.trim))
      )
      .handleError(_ => Left(msg"$what: the editor of the rule failed. Thus it did not run."))

  /** Asks the user about `call`. */
  def ask(approval: RemoteApproval[SshRule], dialog: SshDialog, call: RemoteCall): IO[SshAnswer] =
    val host = call.host.host
    val title = show"${approval.name}: ssh $host"
    val body = show"""The agent asks to run this command on $host, as your user there:
                     |
                     |${CommandLine.of(call.words.map(_.unwrap))}
                     |
                     |It is not a read-only command of the sandbox, and it can change $host or send data from it. "Allow once" runs only this command. The answers for this session cover this command on $host until the session ends. "Always" applies to all sessions of ${approval.instance}. "Always allow" then asks for the rule: you can change the arguments to * (any one word) or ** (at the end: any words), and the host to * (all hosts).""".stripMargin
    askDialog(dialog, title, body)

  /** Asks the user for the rule of "Always allow" for `call`. */
  def askRule(approval: RemoteApproval[SshRule], dialog: SshDialog, call: RemoteCall): IO[Either[Message, SshRule]] =
    val host = call.host.host
    val title = show"${approval.name}: always allow on $host"
    val body = show"The rule that you always allow, in all sessions of ${approval.instance}: the host (or * for all hosts), the command, then its arguments. * is any one word, and ** (only at the end) is any words. The rule must cover the agent's command."
    askEditor(dialog, title, body, SshRule.editorText(host, call.command, call.args), ssh).map(
      _.flatMap(SshRule.fromEditor(_, host, call.command, call.args))
    )

  /** Saves `rule` in `file`, and gives a note when that fails. */
  def keep[R: upickle.default.Writer](file: os.Path, rule: R, what: CommandName): IO[Vector[Message]] =
    RuleLines
      .save(file, rule)
      .as(Vector.empty[Message])
      .handleError(e => Vector(msg"$what: the answer is not saved in $file: ${String.valueOf(e.getMessage)}."))

  /** Saves the answer `answer` for the session: in `session.sessionRules`, when the line
    * covers only `call`. Else it gives a note: the answer covers only this command.
    */
  def keepForSession(session: RemoteSession, answer: RuleAnswer, call: RemoteCall): IO[Vector[Message]] =
    session.sessionRules match
      case Some(file) if exactlySaved(call) => keep(file, exactRule(answer, call), ssh)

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
        keep(approval.saved, exactRule(RuleAnswer.Deny, call), ssh).as(
          Verdict.Refuse(msg"$ssh: the user always denies this command on $host.")
        )

      case SshAnswer.AllowOnce => IO.pure(Verdict.Run(call.words, Vector.empty))

      case SshAnswer.AllowSession => keepForSession(session, RuleAnswer.Allow, call).map(Verdict.Run(call.words, _))

      case SshAnswer.AllowAlways =>
        askRule(approval, dialog, call).flatMap {
          case Left(why) => IO.pure(Verdict.Refuse(why))

          case Right(rule) => keep(approval.saved, rule, ssh).map(Verdict.Run(call.words, _))
        }
    }

  /** The rules of the Nix settings, of the saved answers (`read` reads a file) and of
    * the session.
    */
  def rules[R](approval: RemoteApproval[R], session: Option[os.Path], read: os.Path => IO[Vector[R]]): IO[Vector[R]] =
    (read(approval.saved), session.traverse(read).map(_.toVector.flatten)).mapN(approval.rules ++ _ ++ _)

  /** What the rules decide (`byRules`), else what the user answers in `dialog`
    * (`answer`), else `off` when the dialog is off. One dialog at a time: the lock
    * `lock` serializes them, and after it, the rules can have an answer of the dialog
    * before.
    */
  def ruledOrAsked[R, V](
      approval: RemoteApproval[R],
      all: IO[Vector[R]],
      byRules: Vector[R] => Option[V],
      off: => V,
      lock: os.RelPath
  )(answer: SshDialog => IO[V]): IO[V] =
    all.flatMap(rules =>
      byRules(rules) match
        case Some(verdict) => IO.pure(verdict)

        case None =>
          approval.dialog match
            case None => IO.pure(off)

            case Some(dialog) =>
              Files.exclusiveLock(approval.saved / os.up / lock).use(_ =>
                all.flatMap(again =>
                  byRules(again) match
                    case Some(verdict) => IO.pure(verdict)

                    case None => answer(dialog)
                )
              )
    )

  /** What agent-host-command does with `call`: see the header of this file. */
  def decide(remote: Remote, session: RemoteSession, call: RemoteCall): IO[Verdict] =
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
    val off = Verdict.Refuse(
      readOnly(remote, call).left.getOrElse(msg"$ssh: no rule allows this command.") +
        " No rule allows it, and the dialog is off (programs.agent-sandbox.approvals.ssh.enable)."
    )
    ruledOrAsked(remote.approval, rules(remote.approval, session.sessionRules, SshRule.readFile), byRules, off, os.rel / "ssh-approve.lock")(
      answered(remote, _, session, call)
    )

  /** The answer to a request for a command on a remote host. */
  def remoteAnswer(config: Config, remote: Remote, request: Request): IO[Answer] = async[IO] {
    val hosts = RemoteSsh.fromEnv.await.map(_.ssh)
    val sessionRules = sessionFile(SandboxEnvVar.SshSessionRules).await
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

  /** The file of the answers "for this session" in `variable`. None: such an answer
    * applies to this command or copy only.
    */
  def sessionFile(variable: SandboxEnvVar): IO[Option[os.Path]] =
    IO(sys.env.get(variable.name).filter(_.startsWith("/")).map(os.Path(_)))

  /** The name of the copies with scp in messages. */
  val scp: CommandName = CommandName("scp")

  /** Asks the user about `request`. */
  def askCopy(approval: RemoteApproval[ScpRule], dialog: SshDialog, request: ScpRequest): IO[SshAnswer] =
    val host = request.host
    val change = request.direction match
      case ScpDirection.Upload => show"It can add or change files on $host."

      case ScpDirection.Download => show"It brings data from $host into the sandbox."
    val title = show"${approval.name}: scp $host"
    val body = show"""The agent asks to copy with scp, as your user on $host:
                     |
                     |${request.line}
                     |
                     |$change "Allow once" allows only this copy. The answers for this session cover this copy until the session ends. "Always" applies to all sessions of ${approval.instance}. "Always allow" then asks for the rule: you can change a part of a path to * (any text in that part) or ** (any parts), and the host to * (all hosts).""".stripMargin
    askDialog(dialog, title, body)

  /** Asks the user for the rule of "Always allow" for `request`. */
  def askCopyRule(approval: RemoteApproval[ScpRule], dialog: SshDialog, request: ScpRequest): IO[Either[Message, ScpRule]] =
    val title = show"${approval.name}: always allow scp to and from ${request.host}"
    val body = show"The rule that you always allow, in all sessions of ${approval.instance}: the host (or * for all hosts), upload or download, -r for a directory, the local path and the remote path. In a part of a path, * is any text, and ** is any parts. The rule must cover the agent's copy."
    askEditor(dialog, title, body, ScpRule.editorText(request), scp).map(_.flatMap(ScpRule.fromEditor(_, request)))

  /** Saves the answer `answer` for `request` in `file`, when a rule can cover only this
    * copy.
    */
  def keepCopy(file: Option[os.Path], answer: RuleAnswer, request: ScpRequest): IO[Unit] =
    (file, ScpRule.exact(answer, request)).tupled.traverse_((f, rule) => keep(f, rule, scp))

  /** What the user's answer to `request` does. Right: the copy goes through. */
  def answeredCopy(approval: RemoteApproval[ScpRule], dialog: SshDialog, session: Option[os.Path], request: ScpRequest): IO[Either[Message, Unit]] =
    val host = request.host
    askCopy(approval, dialog, request).flatMap {
      case SshAnswer.Deny => IO.pure(Left(msg"$scp: the user denied this copy with $host."))

      case SshAnswer.DenySession =>
        keepCopy(session, RuleAnswer.Deny, request).as(Left(msg"$scp: the user denied this copy with $host for this session."))

      case SshAnswer.DenyAlways =>
        keepCopy(Some(approval.saved), RuleAnswer.Deny, request).as(Left(msg"$scp: the user always denies this copy with $host."))

      case SshAnswer.AllowOnce => IO.pure(Right(()))

      case SshAnswer.AllowSession => keepCopy(session, RuleAnswer.Allow, request).as(Right(()))

      case SshAnswer.AllowAlways =>
        askCopyRule(approval, dialog, request).flatMap(_.traverse(rule => keep(approval.saved, rule, scp).void))
    }

  /** Whether `request` goes through: a rule, else the user. Never without one of them. */
  def decideCopy(copy: ScpCopy, session: Option[os.Path], request: ScpRequest): IO[Either[Message, Unit]] =
    def byRules(all: Vector[ScpRule]): Option[Either[Message, Unit]] =
      ScpRule.decide(all, request).map {
        case RuleAnswer.Deny => Left(msg"$scp: a rule of programs.agent-sandbox.approvals.scp denies this copy.")

        case RuleAnswer.Allow => Right(())
      }
    val off = Left(msg"$scp: no rule allows this copy, and the dialog is off (programs.agent-sandbox.approvals.ssh.enable).")
    ruledOrAsked(copy.approval, rules(copy.approval, session, ScpRule.readFile), byRules, off, os.rel / "scp-approve.lock")(
      answeredCopy(copy.approval, _, session, request)
    )

  /** The request of agent-scp-ssh in `line`, for a host of scp of the session. */
  def parseCopy(line: Option[OutputLine], hosts: Vector[SshDestination]): Either[Message, ScpRequest] =
    line
      .toRight(msg"$scp: the request is not one line, or it is too long.")
      .flatMap(l =>
        Either
          .catchNonFatal(upickle.default.read[ScpRequest](l.unwrap))
          .leftMap(e => msg"$scp: the request is not JSON of agent-scp-ssh: ${String.valueOf(e.getMessage)}.")
      )
      .flatMap(r =>
        Either.cond(hosts.contains(r.host), r, msg"$scp: ${r.host} is not a host of scp of this session (the hosts: ${hosts.mkString(", ")}).")
      )

  /** The SFTP server of `host` as the ends of the proxy, with this program's input and
    * output as the client.
    */
  def sftpEnds(copy: ScpCopy, host: SshDestination): Resource[IO, ProxyEnds] =
    Proc
      .running(
        os.proc(RemoteSsh.sftpWords(copy.ssh, host).map(_.unwrap)),
        os.root,
        stdin = os.Pipe,
        stdout = os.Pipe,
        // ssh's messages would go to the terminal of the agent.
        stderr = os.PathRedirect(os.Path("/dev/null"))
      )
      .map { server =>
        val clientOut = java.io.FileOutputStream(java.io.FileDescriptor.out)
        def write(out: java.io.OutputStream)(bytes: ByteVector): IO[Unit] = IO.blocking {
          out.write(bytes.toArray)
          out.flush()
        }
        val closeServer = IO.blocking(server.stdin.close()).attempt.void
        val closeClient = IO.blocking(clientOut.close()).attempt.void
        ProxyEnds(
          clientIn = fs2.io.readInputStream(IO(java.io.FileInputStream(java.io.FileDescriptor.in)), SftpProxy.chunk, closeAfterUse = false),
          clientOut = write(clientOut),
          closeClient = closeClient,
          serverIn = write(server.stdin),
          closeServer = closeServer,
          serverOut = fs2.io.readInputStream(IO(server.stdout.wrapped), SftpProxy.chunk, closeAfterUse = false),
          endAll = closeClient >> closeServer >> IO.blocking(if server.isAlive() then server.destroy())
        )
      }

  /** One copy with scp: see the header of this file. */
  def copyProgram(copy: ScpCopy): ScriptT[ExitCode] = async[ScriptT] {
    val line = StreamHandoff.request(Bytes(requestLimit.toLong)).liftToScript.await
    val hosts = RemoteSsh.scpFromEnv.liftToScript.await
    val session = sessionFile(SandboxEnvVar.ScpSessionRules).liftToScript.await
    val request = hosts.flatMap(parseCopy(line, _))
    val allowed = request.flatTraverse(r => decideCopy(copy, session, r).map(_.as(r))).liftToScript.await
    allowed match
      case Left(why) =>
        StreamHandoff.refuse(why).liftToScript.await
        ExitCode.Error

      case Right(r) =>
        StreamHandoff.accept.liftToScript.await
        // The client already got `OK`: a stop is the end of its stream. The reason would
        // go to the terminal of the agent.
        sftpEnds(copy, r.host).use(SftpProxy.run(ScpPlan.of(r), _)).liftToScript.await match
          case Right(()) => ExitCode.Success

          case Left(_) => ExitCode.Error
  }

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    config.scp match
      case Some(copy) => copyProgram(copy).await

      case None =>
        val bytes = IO.blocking(System.in.readNBytes(requestLimit + 1)).liftToScript.await
        val answer = (parseRequest(bytes), config.remote) match
          case (Left(reason), _) => Answer(refused, Stdout(""), Vector(reason))

          case (Right(request), Some(remote)) => remoteAnswer(config, remote, request).liftToScript.await

          case (Right(request), None) => local(config, request).liftToScript.await
        Output.plain.print(render(answer)).liftToScript.await
        ExitCode.Success
  }
