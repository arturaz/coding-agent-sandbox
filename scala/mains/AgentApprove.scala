// agent-approve (nix/module/sandbox.nix): asks the user whether a coding agent in the
// sandbox can reach a domain that is not listed. nono's proxy holds the request and
// asks this program through nono's approval webhook (nono's
// docs/protocols/approval-webhook-v1.md): an HTTP POST with a JSON body, on a socket of
// the session (`Approval` in agent-sandbox). agent-sandbox runs it one time for each
// request. nono asks about an HTTPS request with its method and path (`Asked.Request`,
// through the fallback route, `fallback` in agent-sandbox), and about another
// connection with its domain and port only (`Asked.Connection`). First agent-approve
// applies the rules of the agent and profile (`ApprovalRule`): those of the Nix
// settings (`Config.rules`) and those that the answers "always" saved (`Config.saved`).
// A deny rule wins. Without a rule, it shows `dialog`. It answers nono on its output:
// `denied` or `granted` (this request only), `deny_session` or `allow_session` (until
// the session ends: `Asked.scope`). No answer, an answer that it does not know, and a
// request that it cannot read deny only the request.
// See docs/agent-sandbox.md.
package agentsandbox.approve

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
  *   The agent and profile (`claude`, `claude-work`, `agent-shell`): the rules and the
  *   saved answers are its own.
  * @param dialog
  *   The program that asks the user. Its arguments: the seconds that it waits, the
  *   title, the text. It prints a word of `Answer`. Anything else denies.
  * @param timeout
  *   How long the dialog waits for the user. nono waits longer (`Approval.timeout` in
  *   agent-sandbox).
  * @param pathEditor
  *   The program that asks for the paths that "Always allow" covers. Its arguments:
  *   the seconds that it waits, the title, the text, the path to start with. It
  *   prints the pattern (`PathPattern`). No output: the user did not give one.
  * @param rules
  *   The rules of the Nix settings (`approvals.rules`).
  * @param saved
  *   The file with the rules that the answers "Always deny" and "Always allow" add,
  *   one on each line (`ApprovalRule.parse`). Outside the sandbox: the agent cannot
  *   change it.
  */
final case class Config(
    name: CommandName,
    instance: CommandName,
    dialog: os.Path,
    pathEditor: os.Path,
    timeout: Seconds,
    rules: Vector[ApprovalRule],
    saved: os.Path
) derives upickle.default.Reader

/** The body of nono's HTTP request: JSON. */
object RequestBody extends TextNewtype
type RequestBody = RequestBody.Type

/** What nono asks about. */
enum Asked:
  /** A connection that nono does not decrypt: it knows only the host and the port. */
  case Connection(to: Destination)

  /** An HTTPS request that nono decrypted (`capability_type` `endpoint`). */
  case Request(to: Destination, method: HttpMethodName, path: UrlPath)

  def destination: Destination = this match
    case Connection(to) => to

    case Request(to, _, _) => to

  /** The method that an answer for the session or "always" covers. None: all, and
    * all connections.
    */
  def scopeMethod: Option[HttpMethodName] = this match
    case Connection(_) => None

    case Request(_, method, _) => Some(method)

  /** What an answer for the session or "always" covers, for the dialog. nono's rule
    * for a request matches each method and path, thus its answer covers the method
    * on the domain.
    */
  def scope: Noun = this match
    case Connection(to) => Noun(show"all connections to $to")

    case Request(to, method, _) => Noun(show"all $method requests to $to")

/** A title of the dialog. */
object DialogTitle extends TextNewtype
type DialogTitle = DialogTitle.Type

/** The text of the dialog, under its title. */
object DialogBody extends TextNewtype
type DialogBody = DialogBody.Type

/** What the dialog shows. */
final case class DialogText(title: DialogTitle, body: DialogBody)

/** The answer of the user, with the word that the dialog prints. */
enum Answer(val word: String):
  /** Only this request. */
  case Deny extends Answer("deny")

  case DenySession extends Answer("deny-session")

  /** Also in the later sessions of this agent and profile, in all projects. */
  case DenyAlways extends Answer("deny-always")

  case AllowSession extends Answer("allow-session")

  /** Also in the later sessions of this agent and profile, in all projects. */
  case AllowAlways extends Answer("allow-always")

/** A rule, and where it is: the Nix settings, or the file of saved rules. */
final case class Found(rule: ApprovalRule, source: Noun)

/** The decision of a rule. */
final case class Ruled(decision: Decision, found: Found)

/** nono's decision, with its spelling in the webhook's answer. */
enum Decision(val wire: String):
  /** Only this request. The next request asks agent-approve again. */
  case Granted extends Decision("granted")

  /** The same scope (`Asked.scope`), until the session ends. */
  case AllowSession extends Decision("allow_session")

  /** The same scope (`Asked.scope`), until the session ends. */
  case DenySession extends Decision("deny_session")

  /** Only this request. */
  case Denied extends Decision("denied")

object Main:
  val name: CommandName = CommandName("agent-approve")

  val command = Service.configCommand(name, Help("Ask the user whether a coding agent in the sandbox can reach a domain that is not listed."))

  /** The most bytes of the request's head (the request line and the headers) and of
    * its body. nono's request is much shorter.
    */
  private val headLimit = 16 * 1024
  private val bodyLimit = 256 * 1024

  /** The most characters of a path in the dialog. A longer path can push the rest of
    * the text out of a notification.
    */
  private val pathLimit = 300

  /** How many times the path editor asks again after a wrong pattern. */
  private val pathTries = 3

  /** Reads the HTTP request from `in`: its head to the empty line, then as many bytes
    * of the body as its `Content-Length` says. It does not read to the end: the input
    * stays open while nono waits for the answer. None: the input ended first, the head
    * or the body is too long, or the head has no `Content-Length`.
    */
  def readBody(in: java.io.InputStream): IO[Option[RequestBody]] = IO.blocking {
    val end = Vector[Byte](13, 10, 13, 10)
    @annotation.tailrec
    def head(bytes: Vector[Byte]): Option[Vector[Byte]] =
      if bytes.endsWith(end) then Some(bytes)
      else if bytes.size >= headLimit then None
      else
        in.read() match
          case -1 => None
          case b => head(bytes :+ b.toByte)
    val header = "content-length:"
    head(Vector.empty)
      .map(bytes => new String(bytes.toArray, "ISO-8859-1"))
      .flatMap(_.split("\r\n").toVector.drop(1).collectFirst {
        case line if line.toLowerCase.startsWith(header) => line.drop(header.length).trim
      })
      .flatMap(_.toIntOption)
      .filter(n => n >= 0 && n <= bodyLimit)
      .map(length => RequestBody(new String(in.readNBytes(length), "UTF-8")))
  }

  /** What nono asks about: a connection (`capability_type` `network`) or an HTTPS
    * request (`endpoint`). Other requests: a reason to deny.
    */
  def asked(body: RequestBody): Either[Message, Asked] =
    for
      json <- Json.read(body.unwrap).toRight(msg"The request is not JSON.")
      request <- json.at("request").toRight(msg"The request has no field request.")
      kind = request.at("capability_type").flatMap(_.strOpt).getOrElse("")
      text = (field: String) => request.at(field).flatMap(_.strOpt).toRight(msg"The request has no $field.")
      asked <- kind match
        case "network" =>
          for host <- text("host")
          yield
            val port = request.at("port").flatMap(_.numOpt).map(_.toLong.toString).getOrElse("?")
            Asked.Connection(Destination(show"$host:$port"))

        case "endpoint" =>
          for
            upstream <- text("upstream")
            to <- upstreamDestination(upstream).toRight(msg"agent-approve does not know the upstream $upstream.")
            method <- text("method")
            path <- text("path")
          yield Asked.Request(to, HttpMethodName(method), UrlPath(path))

        case other => Left(msg"agent-approve asks only about connections and HTTPS requests, not about $other.")
    yield asked

  /** The host and port of nono's `upstream` of a request: `https://example.com` is
    * `example.com:443`. None: not HTTPS.
    */
  def upstreamDestination(upstream: String): Option[Destination] =
    upstream.stripPrefix("https://") match
      case same if same.length == upstream.length => None

      case authority if authority.contains(':') => Some(Destination(authority))

      case host => Some(Destination(show"$host:443"))

  /** The answer in the first line of `dialog`'s output. A word that it does not know
    * denies.
    */
  def answer(output: Stdout): Answer =
    output.unwrap.linesIterator.nextOption().map(_.trim).flatMap(word => Answer.values.find(_.word == word)).getOrElse(Answer.Deny)

  /** Whether `rule` covers `asked`: the same destination, and for a request also its
    * method and path. A connection gets only the rules without a method.
    */
  def applies(rule: ApprovalRule, asked: Asked): Boolean =
    rule.to.unwrap == asked.destination.unwrap && (asked match
      case Asked.Connection(_) => rule.method.isEmpty

      case Asked.Request(_, method, path) => rule.method.forall(_.unwrap == method.unwrap) && rule.paths.matches(path))

  def isDeny(rule: ApprovalRule): Boolean = rule.answer match
    case RuleAnswer.Deny => true

    case RuleAnswer.Allow => false

  /** Whether a deny rule covers some requests of the scope of `asked` (`Asked.scope`),
    * maybe on other paths.
    */
  def deniesInScope(rules: Vector[ApprovalRule], asked: Asked): Boolean =
    rules.exists(rule =>
      isDeny(rule) && rule.to.unwrap == asked.destination.unwrap && (asked match
        case Asked.Connection(_) => rule.method.isEmpty

        case Asked.Request(_, method, _) => rule.method.forall(_.unwrap == method.unwrap))
    )

  /** nono's decision to allow `asked`, by a rule or an answer for `allPaths` (all paths
    * of the method) or not. nono applies an answer for the session to all the scope
    * (`Asked.scope`). Thus it is only for this request when the answer is for some
    * paths, or when a deny rule covers some requests of the scope.
    */
  def allowDecision(allPaths: Boolean, rules: Vector[ApprovalRule], asked: Asked): Decision =
    if allPaths && !deniesInScope(rules, asked) then Decision.AllowSession else Decision.Granted

  /** nono's decision for `asked` by `rules`: a deny rule wins, and a rule for all paths
    * wins over a rule for some paths. None: no rule covers it.
    */
  def ruled(rules: Vector[Found], asked: Asked): Option[Ruled] =
    val (denies, allows) = rules.filter(f => applies(f.rule, asked)).partition(f => isDeny(f.rule))
    val widest = (found: Vector[Found]) => found.sortBy(f => !f.rule.allPaths).headOption
    widest(denies)
      .map(f => Ruled(if f.rule.allPaths then Decision.DenySession else Decision.Denied, f))
      .orElse(widest(allows).map(f => Ruled(allowDecision(f.rule.allPaths, rules.map(_.rule), asked), f)))

  /** The rules of `config`: those of the Nix settings, then those of the saved file.
    * The file ignores a line that is not a rule.
    */
  def rules(config: Config): IO[Vector[Found]] =
    Files
      .readIfExists(config.saved)
      .map(text =>
        config.rules.map(Found(_, Noun("the Nix settings"))) ++
          text.toVector.flatMap(ApprovalRule.parseAll).collect { case Right(rule) => Found(rule, Noun(config.saved.toString)) }
      )

  /** Adds `rule` to `file`. A failure is a reason in nono's audit: the answer still
    * applies to this session.
    */
  def save(file: os.Path, rule: ApprovalRule): IO[Option[Message]] =
    Files
      .append(file, show"${rule.line}\n")
      .as(none[Message])
      .handleError(e => msg"agent-approve could not save the rule in $file: ${e.getMessage}".some)

  /** Asks with `config.pathEditor` for the paths that "Always allow" covers, from the
    * path of `request` without its query. The pattern must match the path of
    * `request`. After a wrong pattern, it asks again, `tries` times in all. None: no
    * answer, or no correct pattern.
    */
  def askPaths(config: Config, request: Asked.Request, cwd: os.Path, problem: Option[Message], tries: Int): IO[Option[PathPattern]] =
    val start = request.path.unwrap.takeWhile(c => c != '?' && c != '#')
    val title = show"${config.name}: always allow ${request.method} ${request.to.unwrap.stripSuffix(":443")}"
    val text =
      problem.fold("")(p => show"$p\n") +
        show"The paths that this answer allows, in all sessions of ${config.instance}: * is any text in one segment, ** is zero or more segments. " +
        show"For example /v1/** allows /v1 and all paths under it. The pattern must match $start."
    val again = (why: Message) =>
      if tries > 1 then askPaths(config, request, cwd, Some(why), tries - 1) else IO.pure(None)
    Proc
      .output(os.proc(config.pathEditor, config.timeout.unwrap.toString, title, text, start), cwd, stdin = os.Pipe)
      .map((status, out) => Option.when(status.isSuccess)(out.unwrap.linesIterator.nextOption().map(_.trim)).flatten.filter(_.nonEmpty))
      .handleError(_ => None)
      .flatMap {
        case None => IO.pure(None)

        case Some(text) =>
          PathPattern.parse(text) match
            case Left(why) => again(why)

            case Right(pattern) if !pattern.matches(request.path) => again(msg"The pattern $pattern does not match $start.")

            case Right(pattern) => IO.pure(Some(pattern))
      }

  /** The title and the text of the dialog. The dialog on Linux escapes the text for
    * the notification's markup.
    */
  def dialogText(config: Config, asked: Asked, cwd: os.Path): DialogText =
    val always = asked match
      case Asked.Connection(_) =>
        show"The answers for this session and \"Always\" cover ${asked.scope}. \"Always\" applies to all sessions of ${config.instance}."

      case Asked.Request(_, _, _) =>
        show"The answers for this session and \"Always deny\" cover ${asked.scope}. \"Always allow\" asks for the paths that it covers. \"Always\" applies to all sessions of ${config.instance}."
    val warning = "An allowed domain gets these requests: the agent can send data to it. Allow it only if you know it and the work needs it."
    asked match
      case Asked.Connection(to) =>
        DialogText(
          DialogTitle(show"${config.name} connects to $to"),
          DialogBody(show"Project: $cwd\nThe domain is not in the list of the sandbox. The proxy sees only the domain and the port. $warning $always")
        )

      case Asked.Request(to, method, path) =>
        val shown = if path.unwrap.length > pathLimit then path.unwrap.take(pathLimit) + "..." else path.unwrap
        val host = to.unwrap.stripSuffix(":443")
        DialogText(
          DialogTitle(show"${config.name}: $method $host"),
          DialogBody(show"$method https://$host$shown\nProject: $cwd\nThe domain is not in the list of the sandbox. $warning $always")
        )

  /** Asks the user with `config.dialog`. A dialog that fails denies. */
  def ask(config: Config, asked: Asked, cwd: os.Path): IO[Answer] =
    val shown = dialogText(config, asked, cwd)
    Proc
      .output(os.proc(config.dialog, config.timeout.unwrap.toString, shown.title.unwrap, shown.body.unwrap), cwd, stdin = os.Pipe)
      .map((status, out) => if status.isSuccess then answer(out) else Answer.Deny)
      .handleError(_ => Answer.Deny)

  /** nono's decision for `asked`: from the rules, else from the dialog. An answer
    * "always" adds a rule to `config.saved`.
    */
  def decide(config: Config, asked: Asked, cwd: os.Path): IO[String] = async[IO] {
    val scope = asked.scope
    val found = rules(config).await
    val all = found.map(_.rule)
    val allowed = (decision: Decision, saved: Option[Message]) =>
      val narrowed = decision match
        case Decision.Granted => msg"A deny rule covers some requests of $scope, or the answer covers some paths only: thus only this request.".some

        case Decision.AllowSession | Decision.DenySession | Decision.Denied => None
      response(decision, saved.orElse(narrowed))
    ruled(found, asked) match
      case Some(Ruled(decision, f)) => response(decision, msg"The rule \"${f.rule.line}\" in ${f.source} applies.".some)

      case None =>
        ask(config, asked, cwd).await match
          case Answer.Deny => response(Decision.Denied, msg"The user denied the request, or did not answer.".some)

          case Answer.DenySession => response(Decision.DenySession, msg"The user denied $scope for this session.".some)

          case Answer.DenyAlways =>
            val failed = save(config.saved, ApprovalRule(RuleAnswer.Deny, asked.destination, asked.scopeMethod, PathPattern.all)).await
            response(Decision.DenySession, failed.orElse(msg"The user always denies $scope.".some))

          case Answer.AllowSession => allowed(allowDecision(true, all, asked), None)

          case Answer.AllowAlways =>
            asked match
              case Asked.Connection(to) =>
                val failed = save(config.saved, ApprovalRule(RuleAnswer.Allow, to, None, PathPattern.all)).await
                allowed(allowDecision(true, all, asked), failed)

              case request: Asked.Request =>
                askPaths(config, request, cwd, None, pathTries).await match
                  case None => response(Decision.Denied, msg"The user gave no paths to allow.".some)

                  case Some(paths) =>
                    val rule = ApprovalRule(RuleAnswer.Allow, request.to, Some(request.method), paths)
                    allowed(allowDecision(rule.allPaths, all, asked), save(config.saved, rule).await)
  }

  /** The HTTP response with nono's decision. */
  def response(decision: Decision, reason: Option[Message]): String =
    val body =
      ujson.Obj.from(Vector("decision" -> ujson.Str(decision.wire)) ++ reason.map(r => "reason" -> ujson.Str(r.unwrap))).render()
    val length = body.getBytes("UTF-8").length
    show"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: $length\r\nConnection: close\r\n\r\n" + body

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    val cwd = IO(os.pwd).liftToScript.await
    val body = readBody(System.in).liftToScript.await
    val question = body.toRight(msg"The request is not HTTP with a Content-Length.").flatMap(asked)
    val text = question match
      case Left(reason) => response(Decision.Denied, reason.some)

      case Right(question) => decide(config, question, cwd).liftToScript.await
    Output.plain.print(text).liftToScript.await
    ExitCode.Success
  }
