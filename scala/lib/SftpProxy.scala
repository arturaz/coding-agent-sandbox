// The streams of one copy with scp (agent-host-command): the packets of the client (scp
// in the sandbox, on this program's input and output) and of the server (`ssh -s <host>
// sftp`) go through `SftpFilter`, one at a time, in the order they come. See
// SftpFilter.scala and docs/agent-sandbox.md.
package agentsandbox.lib

import cats.effect.IO
import cats.syntax.all.*
import fs2.Stream
import fs2.interop.scodec.StreamDecoder
import scodec.bits.ByteVector

/** What comes to the filter. */
enum ProxyEvent:
  case FromClient(frame: SftpFrame)

  case FromServer(frame: SftpFrame)

  /** The client closed its side: the server gets no more requests. */
  case ClientEnded

  /** The server closed its side: the copy is at its end. */
  case ServerEnded

/** The ends of a proxy: how it reads and writes each side.
  *
  * @param closeServer
  *   Closes the input of the server: it then ends.
  * @param endAll
  *   Ends both sides at once, after an error. Their reads then end.
  */
final case class ProxyEnds(
    clientIn: Stream[IO, Byte],
    clientOut: ByteVector => IO[Unit],
    closeClient: IO[Unit],
    serverIn: ByteVector => IO[Unit],
    closeServer: IO[Unit],
    serverOut: Stream[IO, Byte],
    endAll: IO[Unit]
)

object SftpProxy:

  /** How many bytes each read takes at most: the size of a packet of scp's data. */
  val chunk: Int = 64 * 1024

  /** The packets in `bytes`. */
  private def frames(bytes: Stream[IO, Byte]): Stream[IO, SftpFrame] =
    bytes.through(StreamDecoder.many(Sftp.frame).toPipeByte[IO])

  /** Sends what the filter sends. Left: the filter stopped the copy. */
  private def send(ends: ProxyEnds, out: Vector[SftpOut]): IO[Either[Message, Unit]] =
    out.traverse {
      case SftpOut.ToServer(frame) => Sftp.wire(frame).traverse(ends.serverIn)

      case SftpOut.ToClient(frame) => Sftp.wire(frame).traverse(ends.clientOut)

      case SftpOut.Stop(why) => IO.pure(Left(why))
    }.map(_.sequence.void)

  /** Runs the copy of `plan` between the ends until the server ends. Left: why the
    * filter stopped it. The client's side closes at the end: scp then sees the end.
    */
  def run(plan: ScpPlan, ends: ProxyEnds): IO[Either[Message, Unit]] =
    val events = (frames(ends.clientIn).map(ProxyEvent.FromClient(_)) ++ Stream.emit(ProxyEvent.ClientEnded))
      .merge(frames(ends.serverOut).map(ProxyEvent.FromServer(_)) ++ Stream.emit(ProxyEvent.ServerEnded))
    // The state of the loop: the filter, and the end of the copy when it is known.
    val loop = events
      .evalScan((SftpFilter.start(plan), none[Either[Message, Unit]])) { case ((filter, _), event) =>
        event match
          case ProxyEvent.FromClient(frame) =>
            val step = filter.fromClient(frame)
            send(ends, step.out).map(r => (step.filter, r.left.toOption.map(Left(_))))

          case ProxyEvent.FromServer(frame) =>
            val step = filter.fromServer(frame)
            send(ends, step.out).map(r => (step.filter, r.left.toOption.map(Left(_))))

          case ProxyEvent.ClientEnded => ends.closeServer.as((filter, None))

          case ProxyEvent.ServerEnded => IO.pure((filter, Some(Right(()))))
      }
      .collectFirst { case (_, Some(end)) => end }
      // A side that is not SFTP (the decoder fails) or that cannot be read.
      .handleErrorWith(e => Stream.emit(Left(msg"The copy stopped: ${String.valueOf(e.getMessage)}.")))
      // Ends both sides before the merge stops: its reads end then, and the merge
      // does not wait for them.
      .evalTap {
        case Right(()) => ends.closeClient

        case Left(_) => ends.endAll
      }
      .compile
      .last
    loop.map(_.getOrElse(Left(msg"The copy stopped without an end.")))
