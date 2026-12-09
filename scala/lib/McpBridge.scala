// A bridge between an MCP client on stdio (one JSON-RPC message per line) and an MCP
// server over Streamable HTTP (https://modelcontextprotocol.io/specification/2025-06-18/basic/transports).
// `agent-mcp` runs it (scala/mains/AgentMcp.scala). See docs/agent-sandbox.md.
//
// - Each line of stdin is one POST. The lines go in parallel: a slow tool call does not
//   stop the next request.
// - No read timeout: a server can send the headers of an answer only when the call is
//   done (Metals does so).
// - A request that fails (no connection, an HTTP error, an answer without its response)
//   gets a JSON-RPC error for its own id. The bridge continues.
// - After `initialize`, each request has the session's `Mcp-Session-Id` and
//   `MCP-Protocol-Version`, and one GET stream takes the server's own messages.
// - At the end of stdin, the bridge waits for the open requests, ends the session
//   (DELETE) and stops.
// - All lines to stdout go through one queue: two answers never mix.
package agentsandbox.lib

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.{Console, Queue, Supervisor}
import cats.syntax.all.*
import fs2.Stream
import org.http4s.{Header, MediaType, Method, Request, Response, ServerSentEvent, Status, Uri}
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.*
import scala.concurrent.duration.Duration
import scala.scalanative.posix.unistd

/** The session that the server gave in its answer to `initialize` (`Mcp-Session-Id`). */
object McpSessionId extends TextNewtype
type McpSessionId = McpSessionId.Type

/** The version of the protocol that the server chose in its answer to `initialize`. */
object McpProtocolVersion extends TextNewtype
type McpProtocolVersion = McpProtocolVersion.Type

/** The code of a JSON-RPC error. */
object JsonRpcErrorCode extends IntNewtype:
  /** The line from the client is not JSON. */
  val parseError: JsonRpcErrorCode = JsonRpcErrorCode(-32700)

  /** The bridge did not get a response from the server. */
  val internalError: JsonRpcErrorCode = JsonRpcErrorCode(-32603)

type JsonRpcErrorCode = JsonRpcErrorCode.Type

/** What the bridge knows about the session, after `initialize`.
  *
  * @param id
  *   The server's session. `None` before `initialize`, or when the server has no
  *   sessions.
  * @param protocolVersion
  *   `None` before the answer to `initialize`.
  */
final case class McpSession(id: Option[McpSessionId], protocolVersion: Option[McpProtocolVersion])

object McpSession:
  val none: McpSession = McpSession(None, None)

/** One line from the client.
  *
  * @param requestIds
  *   The ids of the requests in it (messages with a method and an id). A failure
  *   answers each of them. Notifications and responses have none.
  */
final case class ClientMessage(json: ujson.Value, requestIds: Vector[ujson.Value], isInitialize: Boolean)

object ClientMessage:
  def of(json: ujson.Value): ClientMessage =
    val requests = messages(json).filter(_.at("method").isDefined)
    ClientMessage(
      json,
      requests.flatMap(_.at("id")),
      requests.exists(_.at("method").flatMap(_.strOpt).contains("initialize"))
    )

  /** The messages of a line: the elements of a batch, or the line's one message. */
  def messages(json: ujson.Value): Vector[ujson.Value] = json.arrOpt.map(_.toVector).getOrElse(Vector(json))

/** The parts of one bridge's run.
  *
  * @param out
  *   The lines to stdout. `None` ends the output.
  * @param log
  *   Writes a line to the log file and to stderr.
  */
private final class McpBridgeRun(
    http: Client[IO],
    endpoint: Uri,
    out: Queue[IO, Option[ujson.Value]],
    session: Ref[IO, McpSession],
    log: Message => IO[Unit]
):
  private val sessionHeader = ci"Mcp-Session-Id"
  private val versionHeader = ci"MCP-Protocol-Version"

  private val acceptBoth = Header.Raw(ci"Accept", "application/json, text/event-stream")
  private val acceptStream = Header.Raw(ci"Accept", "text/event-stream")

  private def sessionHeaders: IO[Vector[Header.Raw]] = session.get.map { s =>
    s.id.map(id => Header.Raw(sessionHeader, id.unwrap)).toVector ++
      s.protocolVersion.map(v => Header.Raw(versionHeader, v.unwrap)).toVector
  }

  def emit(json: ujson.Value): IO[Unit] = out.offer(Some(json))

  def error(id: ujson.Value, code: JsonRpcErrorCode, why: Message): IO[Unit] =
    emit(
      ujson.Obj(
        "jsonrpc" -> "2.0",
        "id" -> id,
        "error" -> ujson.Obj("code" -> code.unwrap, "message" -> why.unwrap)
      )
    )

  /** POSTs `message`, and writes the server's messages to stdout. A request of it that
    * gets no response gets an error.
    */
  def post(message: ClientMessage): IO[Unit] =
    for
      headers <- sessionHeaders
      request = Request[IO](Method.POST, endpoint)
        .withEntity(message.json.render())
        .withContentType(`Content-Type`(MediaType.application.json))
        .putHeaders(acceptBoth +: headers)
      answered <- Ref.of[IO, Set[ujson.Value]](Set.empty)
      result <- http.run(request).use(answer(message, _, answered)).attempt
      problem = result.fold(e => Some(msg"${Method.POST.name} ${endpoint.renderString}: $e."), identity)
      done <- answered.get
      missing = message.requestIds.filterNot(done.contains)
      why = problem.getOrElse(msg"The server's answer has no response for this request.")
      _ <- log(why).whenA(problem.isDefined || missing.nonEmpty)
      _ <- missing.traverse_(error(_, JsonRpcErrorCode.internalError, why))
    yield ()

  /** Writes the messages of `response` to stdout. Gives why the answer is wrong, if it
    * is.
    */
  private def answer(
      message: ClientMessage,
      response: Response[IO],
      answered: Ref[IO, Set[ujson.Value]]
  ): IO[Option[Message]] =
    def one(json: ujson.Value): IO[Unit] =
      val responseIds = ClientMessage.messages(json).filter(_.at("method").isEmpty).flatMap(_.at("id"))
      answered.update(_ ++ responseIds) >> remember(response, json).whenA(message.isInitialize) >> emit(json)

    response.status match
      // A notification or a response: the server answers nothing.
      case Status.Accepted => IO.pure(None)

      case status if !status.isSuccess =>
        response.bodyText.compile.string.map(body =>
          Some(msg"${Method.POST.name} ${endpoint.renderString}: HTTP ${status.code}: ${body.take(500)}.")
        )

      case _ =>
        response.contentType.map(_.mediaType) match
          case Some(media) if media.satisfies(MediaType.application.json) =>
            response.bodyText.compile.string.flatMap { body =>
              Json.read(body) match
                case Some(json) => one(json).as(None)

                case None => IO.pure(Some(msg"The server's answer is not JSON: ${body.take(500)}."))
            }

          case Some(media) if media.satisfies(MediaType.`text/event-stream`) =>
            events(response).evalMap(one).compile.drain.as(None)

          case other =>
            IO.pure(Some(msg"The server's answer has the content type ${other.fold("(none)")(m => show"${m.mainType}/${m.subType}")}."))

  /** After `initialize`: the session and the protocol version of the server's answer. */
  private def remember(response: Response[IO], json: ujson.Value): IO[Unit] =
    val id = response.headers.get(sessionHeader).map(h => McpSessionId(h.head.value))
    val version = ClientMessage
      .messages(json)
      .flatMap(_.at("result", "protocolVersion").flatMap(_.strOpt))
      .headOption
      .map(McpProtocolVersion(_))
    session.update(s => McpSession(id.orElse(s.id), version.orElse(s.protocolVersion)))

  /** The JSON messages of a stream of server-sent events: the data of each event. */
  private def events(response: Response[IO]): Stream[IO, ujson.Value] =
    response.body
      .through(ServerSentEvent.decoder[IO])
      .map(_.data)
      .unNone
      .filter(_.trim.nonEmpty)
      .evalMapFilter(data =>
        Json.read(data) match
          case Some(json) => IO.pure(Some(json))

          case None => log(msg"An event of the server is not JSON: ${data.take(500)}.").as(None)
      )

  /** The GET stream of the server's own messages (requests and notifications), until
    * it ends. A server without it answers 405.
    */
  val listen: IO[Unit] =
    sessionHeaders
      .flatMap { headers =>
        http.run(Request[IO](Method.GET, endpoint).putHeaders(acceptStream +: headers)).use { response =>
          response.status match
            case Status.MethodNotAllowed => log(msg"The server has no GET stream (HTTP 405).")

            case status if status.isSuccess =>
              events(response).evalMap(emit).compile.drain >> log(msg"The server's GET stream ended.")

            case status => log(msg"${Method.GET.name} ${endpoint.renderString}: HTTP ${status.code}.")
        }
      }
      .handleErrorWith(e => log(msg"${Method.GET.name} ${endpoint.renderString}: $e."))

  /** Ends the session on the server, if it gave one. */
  val delete: IO[Unit] =
    session.get.flatMap(_.id.traverse_ { _ =>
      sessionHeaders
        .flatMap(headers =>
          http.run(Request[IO](Method.DELETE, endpoint).putHeaders(headers)).use { response =>
            response.status match
              // The server does not let clients end a session.
              case Status.MethodNotAllowed => IO.unit

              case status if status.isSuccess => IO.unit

              case status => log(msg"${Method.DELETE.name} ${endpoint.renderString}: HTTP ${status.code}.")
          }
        )
        .handleErrorWith(e => log(msg"${Method.DELETE.name} ${endpoint.renderString}: $e."))
    })

object McpBridge:

  /** How many bytes of stdin one read takes. */
  private val readSize = 64 * 1024

  /** The client. No timeouts: an answer can come after a long time (a tool call of
    * Metals sends its headers only when it is done), and the GET stream is quiet for a
    * long time. No TLS: the server is on the loopback.
    */
  private val client: Resource[IO, Client[IO]] =
    EmberClientBuilder
      .default[IO]
      .withoutTLSContext
      .withTimeout(Duration.Inf)
      .withIdleConnectionTime(Duration.Inf)
      .build

  /** Bridges stdin and stdout to the MCP server at `endpoint`, until the end of stdin.
    * Writes what it does and each failure to `logFile`, and the failures to stderr.
    */
  def run(endpoint: Uri, logFile: os.Path): IO[Unit] =
    val pid = Pid(unistd.getpid())
    def log(line: Message): IO[Unit] = Files.append(logFile, show"[$pid] $line\n")
    def logError(line: Message): IO[Unit] = log(line) >> Console[IO].errorln(line)
    client.use { http =>
      for
        out <- Queue.unbounded[IO, Option[ujson.Value]]
        session <- Ref.of[IO, McpSession](McpSession.none)
        bridge = McpBridgeRun(http, endpoint, out, session, logError)
        writer <- Stream
          .fromQueueNoneTerminated(out)
          .map(json => show"${json.render()}\n")
          .through(fs2.text.utf8.encode)
          .through(fs2.io.stdout[IO])
          .compile
          .drain
          .start
        _ <- log(msg"The bridge to ${endpoint.renderString} started.")
        _ <- Supervisor[IO](await = false).use { listeners =>
          for
            listenOnce <- listeners.supervise(bridge.listen).void.memoize
            _ <- Supervisor[IO](await = true).use { requests =>
              fs2.io
                .stdinUtf8[IO](readSize)
                .through(fs2.text.lines)
                .filter(_.trim.nonEmpty)
                .evalMap(line =>
                  Json.read(line) match
                    case None =>
                      logError(msg"A line of the client is not JSON: ${line.take(500)}.") >>
                        bridge.error(ujson.Null, JsonRpcErrorCode.parseError, msg"The line is not JSON.")

                    // The client waits for the answer to `initialize` before its next
                    // request. The next requests need the session that it gives.
                    case Some(json) =>
                      val message = ClientMessage.of(json)
                      if message.isInitialize then bridge.post(message) >> session.get.flatMap(s => listenOnce.whenA(s.protocolVersion.isDefined))
                      else requests.supervise(bridge.post(message)).void
                )
                .compile
                .drain
            }
          yield ()
        }
        _ <- bridge.delete
        _ <- out.offer(None) >> writer.joinWithUnit
        _ <- log(msg"The bridge to ${endpoint.renderString} stopped.")
      yield ()
    }
