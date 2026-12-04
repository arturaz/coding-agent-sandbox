// POSIX Unix domain socket helpers (connecting, probing, writing).
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*
import scala.annotation.tailrec
import scala.scalanative.posix.sys.{socket, un}
import scala.scalanative.posix.sys.unOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import yantl.{Newtype, Validator, ValidatorRule}

/** A filesystem path short enough for a POSIX `sockaddr_un.sun_path` (at most
  * [[UnixSocketPath.maxBytes]] UTF-8 bytes, so it fits with the NUL terminator on both
  * macOS and Linux).
  */
object UnixSocketPath
    extends Newtype.ValidatedOf(
      Validator.of(
        ValidatorRule.of[os.Path, UnixSocketPath.PathTooLong](p =>
          Option.when(p.toString.getBytes("UTF-8").length > UnixSocketPath.maxBytes)(UnixSocketPath.PathTooLong(p))
        )
      )
    ):
  /** Maximum UTF-8 byte length of a Unix socket path (104-byte `sun_path` on macOS minus NUL). */
  val maxBytes: Int = 103

  /** Validation error when a socket path exceeds [[maxBytes]] UTF-8 bytes. */
  final case class PathTooLong(path: os.Path) derives CanEqual:
    override def toString: String =
      show"Unix socket path $path is ${path.toString.getBytes("UTF-8").length} UTF-8 bytes (max $maxBytes)."

  given Show[UnixSocketPath] = Show.show(_.unwrap.toString)

  /** Parses `path` as a [[UnixSocketPath]], or returns an error [[Message]]. */
  def parse(path: os.Path): Either[Message, UnixSocketPath] =
    make.asString(path).leftMap(Message(_))
type UnixSocketPath = UnixSocketPath.Type

object UnixSocket:

  /** Connects to the stream Unix domain socket at `path` and returns its file
    * descriptor (without `FD_CLOEXEC`, so `exec` inherits it). None when connecting
    * fails.
    */
  def connect(path: UnixSocketPath): IO[Option[FileDescriptor]] = IO.blocking {
    val bytes = path.unwrap.toString.getBytes("UTF-8")
    Zone.acquire { implicit z =>
      val fd = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM, 0)
      if fd < 0 then None
      else
        val addr = alloc[un.sockaddr_un]()
        addr.sun_family = socket.AF_UNIX.toUShort
        bytes.indices.foreach(i => addr.sun_path(i) = bytes(i))
        addr.sun_path(bytes.length) = 0.toByte
        val len = sizeof[un.sockaddr_un].toUInt
        if socket.connect(fd, addr.asInstanceOf[Ptr[socket.sockaddr]], len) == 0 then Some(FileDescriptor(fd))
        else
          val _ = unistd.close(fd)
          None
    }
  }

  /** Whether the stream Unix domain socket at `path` accepts a connection now. */
  def canConnect(path: UnixSocketPath): IO[Boolean] =
    connect(path).flatMap {
      case Some(fd) => close(fd).as(true)

      case None => IO.pure(false)
    }

  /** Writes all UTF-8 bytes of `text` to `fd`. Returns whether all bytes were written. */
  def writeAll(fd: FileDescriptor, text: String): IO[Boolean] = IO.blocking {
    val bytes = text.getBytes("UTF-8")
    Zone.acquire { implicit z =>
      val buf = alloc[Byte](bytes.length)
      bytes.indices.foreach(i => buf(i) = bytes(i))

      @tailrec
      def loop(written: Int): Boolean =
        if written >= bytes.length then true
        else
          val n = unistd.write(fd.unwrap, buf + written, (bytes.length - written).toUSize)
          if n <= 0 then false
          else loop(written + n.toInt)

      loop(0)
    }
  }

  /** Closes `fd`. */
  def close(fd: FileDescriptor): IO[Unit] = IO.blocking {
    val _ = unistd.close(fd.unwrap)
  }
