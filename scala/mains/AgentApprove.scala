// agent-approve (nix/module/sandbox.nix): asks the user whether a coding agent in the
// sandbox can reach a domain that is not listed. nono's proxy holds the request and
// asks this program through nono's approval webhook (nono's
// docs/protocols/approval-webhook-v1.md): an HTTP POST with a JSON body, on a socket of
// the session (`Approval` in agent-sandbox). agent-sandbox runs it one time for each
// request. It shows `dialog`, and answers on its output: `denied`, `granted` (this
// connection only) or `allow_session` (the same host and port, until the session
// ends). No answer, an answer that it does not know, and a request that it cannot read
// deny the request.
// See docs/agent-sandbox.md.
package agentsandbox.approve

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The settings nix/module/sandbox.nix writes.
  *
  * @param name
  *   The command of the sandbox (`claude`, `agent-shell`), for the dialog.
  * @param dialog
  *   The program that asks the user. Its arguments: the seconds that it waits, the
  *   title, the text. It prints `deny`, `once` or `session`. Anything else denies.
  * @param timeout
  *   How long the dialog waits for the user. nono waits longer (`Approval.timeout` in
  *   agent-sandbox).
  */
final case class Config(name: CommandName, dialog: os.Path, timeout: Seconds) derives upickle.default.Reader

/** A host that the agent connects to, and its port: `example.com:443`. */
object Destination extends TextNewtype
type Destination = Destination.Type

/** The body of nono's HTTP request: JSON. */
object RequestBody extends TextNewtype
type RequestBody = RequestBody.Type

/** The answer of the user. */
enum Answer:
  case Deny, Once, Session

/** nono's decision, with its spelling in the webhook's answer. */
enum Decision(val wire: String):
  /** Only this connection. */
  case Granted extends Decision("granted")

  /** The same host and port, until the session ends. */
  case Session extends Decision("allow_session")

  case Denied extends Decision("denied")

object Main:
  val name: CommandName = CommandName("agent-approve")

  val command = Service.configCommand(name, Help("Ask the user whether a coding agent in the sandbox can reach a domain that is not listed."))

  /** The most bytes of the request's head (the request line and the headers) and of
    * its body. nono's request is much shorter.
    */
  private val headLimit = 16 * 1024
  private val bodyLimit = 256 * 1024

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

  /** The host and port of a request about a connection (`capability_type`
    * `network`). Other requests: a reason to deny.
    */
  def destination(body: RequestBody): Either[Message, Destination] =
    for
      json <- Json.read(body.unwrap).toRight(msg"The request is not JSON.")
      request <- json.at("request").toRight(msg"The request has no field request.")
      kind = request.at("capability_type").flatMap(_.strOpt).getOrElse("")
      _ <- Either.cond(kind == "network", (), msg"agent-approve asks only about connections, not about $kind.")
      host <- request.at("host").flatMap(_.strOpt).toRight(msg"The request has no host.")
      port = request.at("port").flatMap(_.numOpt).map(_.toLong.toString).getOrElse("?")
    yield Destination(show"$host:$port")

  /** The answer in the first line of `dialog`'s output. */
  def answer(output: Stdout): Answer =
    output.unwrap.linesIterator.nextOption().map(_.trim) match
      case Some("once") => Answer.Once
      case Some("session") => Answer.Session
      case _ => Answer.Deny

  /** Asks the user with `config.dialog`. A dialog that fails denies. */
  def ask(config: Config, to: Destination, cwd: os.Path): IO[Answer] =
    val title = show"${config.name}: a domain that is not listed"
    val text =
      show"${config.name} in $cwd connects to $to. This domain is not in the list of the sandbox. " +
        "An allowed domain gets all requests: the agent can send data to it. Allow it only if you know it and the work needs it."
    Proc
      .output(os.proc(config.dialog, config.timeout.unwrap.toString, title, text), cwd, stdin = os.Pipe)
      .map((status, out) => if status.isSuccess then answer(out) else Answer.Deny)
      .handleError(_ => Answer.Deny)

  /** The HTTP response with nono's decision. */
  def response(decision: Decision, reason: Option[Message]): String =
    val body =
      ujson.Obj.from(Vector("decision" -> ujson.Str(decision.wire)) ++ reason.map(r => "reason" -> ujson.Str(r.unwrap))).render()
    val length = body.getBytes("UTF-8").length
    show"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: $length\r\nConnection: close\r\n\r\n" + body

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseConfig[Config](command, cliArgs).await
    val cwd = IO(os.pwd).liftToScript.await
    val body = readBody(System.in).liftToScript.await
    val asked = body.toRight(msg"The request is not HTTP with a Content-Length.").flatMap(destination)
    val text = asked match
      case Left(reason) => response(Decision.Denied, reason.some)

      case Right(to) =>
        ask(config, to, cwd).liftToScript.await match
          case Answer.Once => response(Decision.Granted, None)
          case Answer.Session => response(Decision.Session, None)
          case Answer.Deny => response(Decision.Denied, msg"The user denied the request, or did not answer.".some)
    Output.plain.print(text).liftToScript.await
    ExitCode.Success
  }
