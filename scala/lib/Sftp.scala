// The packets of SFTP version 3 (draft-ietf-secsh-filexfer-02), as scodec codecs: the
// frame (length, type, body), and the parts of the bodies that the filter of scp
// (SftpFilter.scala) reads or writes. A body that the filter only passes on stays
// bytes. See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.syntax.all.*
import scodec.{Attempt, Codec, Err}
import scodec.bits.ByteVector
import scodec.codecs.*
import yantl.Newtype

/** The number of a packet type, the first byte of a packet's body. */
object PacketCode extends IntNewtype
type PacketCode = PacketCode.Type

/** A packet type of SFTP version 3. */
enum SftpKind(val code: PacketCode):
  case Init extends SftpKind(PacketCode(1))

  case Version extends SftpKind(PacketCode(2))

  case Open extends SftpKind(PacketCode(3))

  case Close extends SftpKind(PacketCode(4))

  case Read extends SftpKind(PacketCode(5))

  case Write extends SftpKind(PacketCode(6))

  case Lstat extends SftpKind(PacketCode(7))

  case Fstat extends SftpKind(PacketCode(8))

  case Setstat extends SftpKind(PacketCode(9))

  case Fsetstat extends SftpKind(PacketCode(10))

  case Opendir extends SftpKind(PacketCode(11))

  case Readdir extends SftpKind(PacketCode(12))

  case Remove extends SftpKind(PacketCode(13))

  case Mkdir extends SftpKind(PacketCode(14))

  case Rmdir extends SftpKind(PacketCode(15))

  case Realpath extends SftpKind(PacketCode(16))

  case Stat extends SftpKind(PacketCode(17))

  case Rename extends SftpKind(PacketCode(18))

  case Readlink extends SftpKind(PacketCode(19))

  case Symlink extends SftpKind(PacketCode(20))

  case Status extends SftpKind(PacketCode(101))

  case Handle extends SftpKind(PacketCode(102))

  case Data extends SftpKind(PacketCode(103))

  case Name extends SftpKind(PacketCode(104))

  case Attrs extends SftpKind(PacketCode(105))

  case Extended extends SftpKind(PacketCode(200))

  case ExtendedReply extends SftpKind(PacketCode(201))

  /** A type that SFTP version 3 does not have. */
  case Unknown(other: PacketCode) extends SftpKind(other)

object SftpKind:
  private val known: Vector[SftpKind] = Vector(
    Init, Version, Open, Close, Read, Write, Lstat, Fstat, Setstat, Fsetstat, Opendir, Readdir, Remove, Mkdir,
    Rmdir, Realpath, Stat, Rename, Readlink, Symlink, Status, Handle, Data, Name, Attrs, Extended, ExtendedReply
  )

  def of(code: PacketCode): SftpKind = known.find(_.code == code).getOrElse(Unknown(code))

/** The ID of a request. The answer to it has the same ID. */
object RequestId extends LongNewtype
type RequestId = RequestId.Type

/** A path on the SFTP server, as text. */
object SftpPath extends TextNewtype
type SftpPath = SftpPath.Type

/** A handle of an open file or directory that the server gave. */
object SftpHandle extends Newtype.WithoutValidationOf[ByteVector]
type SftpHandle = SftpHandle.Type

/** The flags of an OPEN request (`SSH_FXF_*`). */
object OpenFlags extends LongNewtype:
  val read: OpenFlags = OpenFlags(0x01)
  val write: OpenFlags = OpenFlags(0x02)
  val append: OpenFlags = OpenFlags(0x04)
  val create: OpenFlags = OpenFlags(0x08)
  val truncate: OpenFlags = OpenFlags(0x10)
  val exclusive: OpenFlags = OpenFlags(0x20)

  extension (flags: OpenFlags)
    def has(flag: OpenFlags): Boolean = (flags.unwrap & flag.unwrap) != 0

    /** Whether `flags` has no flag but those of `allowed`. */
    def within(allowed: Vector[OpenFlags]): Boolean = (flags.unwrap & ~allowed.map(_.unwrap).fold(0L)(_ | _)) == 0
type OpenFlags = OpenFlags.Type

/** The flags of the attributes of a file (`SSH_FILEXFER_ATTR_*`). */
object AttrFlags extends LongNewtype:
  val size: AttrFlags = AttrFlags(0x01)
  val uidGid: AttrFlags = AttrFlags(0x02)
  val permissions: AttrFlags = AttrFlags(0x04)
  val times: AttrFlags = AttrFlags(0x08)

  extension (flags: AttrFlags)
    def has(flag: AttrFlags): Boolean = (flags.unwrap & flag.unwrap) != 0

    /** Whether `flags` has no flag but those of `allowed`. */
    def within(allowed: Vector[AttrFlags]): Boolean = (flags.unwrap & ~allowed.map(_.unwrap).fold(0L)(_ | _)) == 0
type AttrFlags = AttrFlags.Type

/** The mode of a file: its type and permissions, as stat(2) has them. */
object SftpMode extends LongNewtype:
  extension (mode: SftpMode) def isDirectory: Boolean = (mode.unwrap & 0xf000L) == 0x4000L
type SftpMode = SftpMode.Type

/** The result of a request in a STATUS answer (`SSH_FX_*`). */
object StatusCode extends LongNewtype:
  val ok: StatusCode = StatusCode(0)
  val permissionDenied: StatusCode = StatusCode(3)
  val failure: StatusCode = StatusCode(4)
type StatusCode = StatusCode.Type

/** The version of SFTP in INIT and VERSION. */
object SftpVersion extends LongNewtype:
  val three: SftpVersion = SftpVersion(3)
type SftpVersion = SftpVersion.Type

/** The text of a STATUS answer, for a person. */
object StatusText extends TextNewtype
type StatusText = StatusText.Type

/** The number of names in a NAME answer. */
object NameCount extends LongNewtype
type NameCount = NameCount.Type

/** A packet: its type, then its body. On the wire, its length comes first. */
final case class SftpFrame(kind: SftpKind, body: ByteVector)

/** A body with an ID first: all requests and answers but INIT and VERSION. */
final case class WithId(id: RequestId, rest: ByteVector)

/** A request with a path after its ID (OPEN, STAT, LSTAT, OPENDIR, MKDIR, REALPATH, ...).
  *
  * @param rest
  *   The fields after the path: the flags and attributes of OPEN and MKDIR.
  */
final case class PathBody(id: RequestId, path: SftpPath, rest: ByteVector)

/** A request or answer with a handle after its ID (READ, WRITE, CLOSE, FSTAT, FSETSTAT,
  * READDIR, and the answer HANDLE).
  *
  * @param rest
  *   The fields after the handle: the offset and length of READ, the data of WRITE, the
  *   attributes of FSETSTAT.
  */
final case class HandleBody(id: RequestId, handle: SftpHandle, rest: ByteVector)

/** The fields of OPEN after the path. */
final case class OpenRest(flags: OpenFlags, attrs: ByteVector)

/** The attributes of a file. Only the flags and the mode: the filter needs no more.
  *
  * @param mode
  *   None: the attributes have no permissions.
  */
final case class AttrsHead(flags: AttrFlags, mode: Option[SftpMode])

/** A NAME answer, with only its first name.
  *
  * @param rest
  *   The fields after the first name.
  */
final case class NameHead(id: RequestId, count: NameCount, first: SftpPath, rest: ByteVector)

/** A STATUS answer. */
final case class StatusBody(id: RequestId, code: StatusCode, message: StatusText, language: StatusText)

/** An INIT or VERSION body.
  *
  * @param extensions
  *   The pairs of names and data of the extensions, as bytes.
  */
final case class VersionBody(version: SftpVersion, extensions: ByteVector)

object Sftp:

  /** The longest packet that the filter takes, as OpenSSH's sftp-server
    * (`SFTP_MAX_MSG_LENGTH`). A longer one stops the transfer.
    */
  val maxLength: Long = 256L * 1024

  private val length: Codec[Long] = uint32.exmap(
    n => if n >= 1 && n <= maxLength then Attempt.successful(n) else Attempt.failure(Err(show"An SFTP packet of $n bytes.")),
    Attempt.successful
  )

  private val kind: Codec[SftpKind] = uint8.xmap(c => SftpKind.of(PacketCode(c)), _.code.unwrap)

  /** A packet on the wire: its length (at most [[maxLength]]), then its type and body. */
  val frame: Codec[SftpFrame] = variableSizeBytesLong(length, (kind :: bytes).as[SftpFrame])

  private val requestId: Codec[RequestId] = uint32.xmap(RequestId(_), _.unwrap)

  /** A string of SFTP: its length, then its bytes. */
  private val string: Codec[ByteVector] = variableSizeBytesLong(uint32, bytes)

  /** A string of SFTP as UTF-8 text. Bytes that are not UTF-8 fail. */
  private val text: Codec[String] = variableSizeBytesLong(uint32, utf8)

  private val path: Codec[SftpPath] = text.xmap(SftpPath(_), _.unwrap)

  private val statusText: Codec[StatusText] = text.xmap(StatusText(_), _.unwrap)

  val withId: Codec[WithId] = (requestId :: bytes).as[WithId]

  val pathBody: Codec[PathBody] = (requestId :: path :: bytes).as[PathBody]

  val handleBody: Codec[HandleBody] = (requestId :: string.xmap(SftpHandle(_), _.unwrap) :: bytes).as[HandleBody]

  val openRest: Codec[OpenRest] = (uint32.xmap(OpenFlags(_), _.unwrap) :: bytes).as[OpenRest]

  val nameHead: Codec[NameHead] =
    (requestId :: uint32.xmap(NameCount(_), _.unwrap) :: path :: bytes).as[NameHead]

  val statusBody: Codec[StatusBody] =
    (requestId :: uint32.xmap(StatusCode(_), _.unwrap) :: statusText :: statusText).as[StatusBody]

  val versionBody: Codec[VersionBody] = (uint32.xmap(SftpVersion(_), _.unwrap) :: bytes).as[VersionBody]

  /** The flags and the mode of the attributes in `attrs`: the size (8 bytes) and the
    * user and group (8 bytes) come before the mode when their flags are set.
    */
  def attrsHead(attrs: ByteVector): Either[Message, AttrsHead] =
    uint32.decode(attrs.bits).toEither.left.map(e => msg"Attributes without flags: ${e.messageWithContext}.").flatMap { r =>
      val flags = AttrFlags(r.value)
      val skip = (if flags.has(AttrFlags.size) then 64L else 0L) + (if flags.has(AttrFlags.uidGid) then 64L else 0L)
      if !flags.has(AttrFlags.permissions) then Right(AttrsHead(flags, None))
      else
        uint32
          .decode(r.remainder.drop(skip))
          .toEither
          .left
          .map(e => msg"Attributes without their mode: ${e.messageWithContext}.")
          .map(m => AttrsHead(flags, Some(SftpMode(m.value))))
    }

  /** `body` decoded with `codec`, all of its bytes. */
  def decode[A](codec: Codec[A], body: ByteVector): Either[Message, A] =
    codec.decodeValue(body.bits).toEither.left.map(e => msg"A packet that is not SFTP: ${e.messageWithContext}.")

  /** `value` encoded with `codec`. */
  def encode[A](codec: Codec[A], value: A): Either[Message, ByteVector] =
    codec.encode(value).toEither.left.map(e => msg"A packet that cannot be SFTP: ${e.messageWithContext}.").map(_.bytes)

  /** The packet `frame`, with its length first. */
  def wire(frame: SftpFrame): Either[Message, ByteVector] = encode(Sftp.frame, frame)

  /** A frame of `kind` with the body `value`. */
  def frameOf[A](kind: SftpKind, codec: Codec[A], value: A): Either[Message, SftpFrame] =
    encode(codec, value).map(SftpFrame(kind, _))

  /** The INIT packet of a client of SFTP version 3, without extensions. */
  val init: Either[Message, ByteVector] =
    frameOf(SftpKind.Init, versionBody, VersionBody(SftpVersion.three, ByteVector.empty)).flatMap(wire)
