// Files and directories: temporary ones, the user's state and settings, reading and
// writing files whole, private files, mount points.
package agentsandbox.lib

import cats.Show
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scala.scalanative.posix.{errno, fcntl, unistd}
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** A POSIX file descriptor. */
object FileDescriptor extends IntNewtype:
  /** The program's input. */
  val stdin: FileDescriptor = FileDescriptor(0)

  /** The program's output. */
  val stdout: FileDescriptor = FileDescriptor(1)

  /** The program's error output. */
  val stderr: FileDescriptor = FileDescriptor(2)
type FileDescriptor = FileDescriptor.Type

@extern
private object FlockExtern:
  def flock(fd: CInt, operation: CInt): CInt = extern

/** A file mode, as install's -m takes it: `0755`. */
object FileMode extends TextNewtype:
  extension (mode: FileMode)
    /** As `stat -c %a` shows it: without the leading zeros. */
    def asStat: String = mode.unwrap.dropWhile(_ == '0')
type FileMode = FileMode.Type

/** A SHA-256 hash, in hexadecimal. */
object Sha256 extends TextNewtype
type Sha256 = Sha256.Type

/** A file and the SHA-256 of its content. */
final case class FileHash(file: os.Path, hash: Sha256)

/** An existing filesystem path with no symbolic link components (`realpath`). Only
  * [[RealPath.resolve]] and [[Files.realPath]] create this type.
  */
object RealPath:
  opaque type Type = os.Path

  given Show[Type] = Show.show(_.toString)

  /** Resolves every symbolic link in `path` (`realpath`). Returns `None` when `path` does
    * not exist or resolution fails.
    */
  def resolve(path: os.Path): IO[Option[Type]] =
    IO.blocking(scala.util.Try(os.Path(path.toNIO.toRealPath())).toOption)

  extension (realPath: Type)
    /** The underlying `os.Path`. */
    def unwrap: os.Path = realPath

    /** Joins `segment` onto this path. Returns `os.Path` because the joined segment may be
      * a symbolic link.
      */
    def /(segment: os.PathChunk): os.Path = realPath / segment
type RealPath = RealPath.Type

object Files:

  /** The SHA-256 of each of `files`, with coreutils' `sha256sum` at `sha256sum`. A file
    * that it cannot read is not in the result (sha256sum says why on stderr).
    */
  def sha256(sha256sum: os.Path, files: Vector[os.Path]): IO[Vector[FileHash]] =
    if files.isEmpty then IO.pure(Vector.empty)
    else
      // `--zero`: each line ends with NUL, and a name with a newline is not escaped.
      Proc
        .output(os.proc(sha256sum, "--zero", "--", files), os.pwd, newlines = Newlines.Kept)
        .map((_, out) =>
          out.unwrap.split('\u0000').toVector.filter(_.nonEmpty).flatMap(line =>
            line.split("  ", 2) match
              case Array(hash, file) => Vector(FileHash(os.Path(file), Sha256(hash)))
              case _                 => Vector.empty
          )
        )

  /** A new temporary directory, removed with everything in it when released. */
  val tempDir: Resource[IO, os.Path] =
    Resource.make(IO.blocking(os.temp.dir()))(dir => IO.blocking(os.remove.all(dir)))

  /** As [[tempDir]], but in `base` (e.g. on a disk, for more than fits in RAM). It
    * removes read-only folders too (a store's).
    */
  def tempDirIn(base: os.Path): Resource[IO, os.Path] =
    Resource.make(IO.blocking(os.temp.dir(dir = base, perms = "rwx------")))(dir =>
      IO.blocking {
        os.walk(dir, includeTarget = true, followLinks = false).filter(os.isDir(_, followLinks = false)).foreach(os.perms.set(_, "rwx------"))
        os.remove.all(dir)
      }
    )

  /** As [[tempDir]], but in RAM and only the user's: in `$XDG_RUNTIME_DIR` (a tmpfs of
    * the user's own), else `/dev/shm`, mode 0700. For files with secrets in them.
    */
  val privateTempDir: Resource[IO, os.Path] =
    Resource.make(IO.blocking {
      val base = sys.env.get("XDG_RUNTIME_DIR").filter(_.nonEmpty).map(os.Path(_)).getOrElse(os.root / "dev" / "shm")
      os.temp.dir(dir = base, perms = "rwx------")
    })(dir => IO.blocking(os.remove.all(dir)))

  /** Where programs keep the user's state: `$XDG_STATE_HOME`, by default
    * `~/.local/state`.
    */
  val stateHome: IO[os.Path] = xdgDir("XDG_STATE_HOME", os.home / ".local" / "state")

  /** Where programs keep the user's settings: `$XDG_CONFIG_HOME`, by default
    * `~/.config`.
    */
  val configHome: IO[os.Path] = xdgDir("XDG_CONFIG_HOME", os.home / ".config")

  /** The directory in the environment variable `name` (XDG's), or `default` if it is
    * not set.
    */
  private def xdgDir(name: String, default: os.Path): IO[os.Path] =
    IO(sys.env.get(name).filter(_.nonEmpty).map(os.Path(_)).getOrElse(default))

  /** Makes `file` with `text` and mode 0600, and the missing directories above it with
    * mode 0700. The mode is set when the file is made, so no other user can open it
    * before. Fails if `file` is there: it never replaces a file.
    */
  def writePrivate(file: os.Path, text: String): IO[Unit] = IO.blocking {
    os.makeDir.all(file / os.up, perms = "rwx------")
    os.write(file, text, perms = "rw-------")
  }

  /** Adds `text` at the end of `file`, and makes the file and the missing directories
    * above it with mode 0700.
    */
  def append(file: os.Path, text: String): IO[Unit] = IO.blocking {
    os.makeDir.all(file / os.up, perms = "rwx------")
    os.write.append(file, text)
  }

  /** Adds `text` at the end of `file`. Makes the file with mode 0600, and the missing
    * directories above it with mode 0700.
    */
  def appendPrivate(file: os.Path, text: String): IO[Unit] = IO.blocking {
    os.makeDir.all(file / os.up, perms = "rwx------")
    if !os.exists(file, followLinks = false) then os.write(file, text, perms = "rw-------")
    else os.write.append(file, text)
  }

  /** A process output that appends each line to `file` (with `pid` in brackets) and
    * writes it to stderr.
    */
  def teeStderr(file: os.Path, pid: Pid): Resource[IO, os.ProcessOutput] =
    Resource
      .fromAutoCloseable(IO.blocking {
        os.makeDir.all(file / os.up, perms = "rwx------")
        java.io.FileOutputStream(file.toIO, true)
      })
      .map { out =>
        os.ProcessOutput.Readlines { line =>
          out.write(show"[$pid] $line\n".getBytes("UTF-8"))
          out.flush()
          System.err.println(line)
        }
      }

  /** Resolves every symbolic link in `path` (`realpath`). Returns `None` when `path` does
    * not exist or resolution fails.
    */
  def realPath(path: os.Path): IO[Option[RealPath]] =
    RealPath.resolve(path)

  /** `file`'s text, if it is a file. */
  /** Those of `paths` that exist. */
  def existing(paths: Seq[os.Path]): IO[Vector[os.Path]] = IO.blocking(paths.toVector.filter(os.exists(_)))

  def readIfExists(file: os.Path): IO[Option[String]] =
    IO.blocking(Option.when(os.isFile(file))(os.read(file)))

  /** Writes `data` (text, bytes) into `file` whole. It writes `<file>.new` next to it,
    * then moves that over `file`, so a reader never sees it half-written.
    */
  def writeWhole(file: os.Path, data: os.Source): IO[Unit] = IO.blocking {
    val tmp = file / os.up / show"${file.last}.new"
    os.write.over(tmp, data)
    os.move.over(tmp, file)
  }

  /** As [[writeWhole]], with mode 0600 (and mode 0700 for missing parent directories). */
  def writeWholePrivate(file: os.Path, text: String): IO[Unit] = IO.blocking {
    os.makeDir.all(file / os.up, perms = "rwx------")
    val tmp = file / os.up / show"${file.last}.new"
    os.write.over(tmp, text, perms = "rw-------")
    os.move.over(tmp, file)
  }

  /** Makes `link` a symlink to `target`, also over an older link, and the folders above
    * it. It makes `<link>.new`, then moves that over `link`, so `link` is never missing.
    */
  def linkOver(link: os.Path, target: os.Path): IO[Unit] = IO.blocking {
    val tmp = link / os.up / show"${link.last}.new"
    os.makeDir.all(link / os.up)
    val _ = os.remove(tmp)
    os.symlink(tmp, target)
    os.move.over(tmp, link)
  }

  /** Whether `path` is a regular file with one name: not a symbolic link, and no other
    * hard link. A program that can write the other name could change the file.
    */
  def isSoleLink(path: os.Path): IO[Boolean] = IO.blocking {
    import scala.scalanative.posix.sys.stat
    import scala.scalanative.posix.sys.statOps.*
    import scala.scalanative.unsafe.*
    Zone {
      val buf = alloc[stat.stat]()
      stat.lstat(toCString(path.toString), buf) == 0 && stat.S_ISREG(buf.st_mode) != 0 && buf.st_nlink.toLong == 1L
    }
  }

  /** Whether something is mounted at `path` (`mountpoint -q`). */
  def isMountPoint(path: os.Path): IO[Boolean] =
    Proc.status(os.proc("mountpoint", "-q", path), os.pwd).map(_.isSuccess)

  /** The directory name for `project` in state stores: its path with `%XX` (UTF-8
    * bytes) for each character that is not a letter, a digit, `-` or `_`. A name that
    * is too long for a directory ends with a hash of the path.
    */
  def projectId(project: os.Path): os.RelPath =
    val name = project.toString
      .getBytes("UTF-8")
      .map(b =>
        if b >= 0 && (b.toChar.isLetterOrDigit || b == '-' || b == '_') then b.toChar.toString
        else show"%${"%02X".format(b & 0xff)}"
      )
      .mkString
    val short = if name.length <= 200 then name else show"${name.take(200)}-${Integer.toHexString(project.toString.hashCode)}"
    os.RelPath(short)

  // Identical on Linux and macOS (sys/file.h).
  private val lockEx: CInt = 2
  private val lockNb: CInt = 4
  private val lockUn: CInt = 8

  /** Holds an exclusive POSIX `flock` on `file` while the resource is in use. Creates
    * `file` and its parent directories (mode 0700) if missing.
    */
  def exclusiveLock(file: os.Path): Resource[IO, Unit] =
    Resource
      .make(IO.blocking {
        os.makeDir.all(file / os.up, perms = "rwx------")
        Zone.acquire { implicit z =>
          val fd = fcntl.open(toCString(file.toString), fcntl.O_CREAT | fcntl.O_RDWR, 0x180.toUInt)
          if fd < 0 then throw java.io.IOException(show"open($file) failed with errno ${errno.errno}")
          if FlockExtern.flock(fd, lockEx) != 0 then
            val err = errno.errno
            val _ = unistd.close(fd)
            throw java.io.IOException(show"flock($file) failed with errno $err")
          FileDescriptor(fd)
        }
      })(fd =>
        IO.blocking {
          val _ = FlockExtern.flock(fd.unwrap, lockUn)
          val _ = unistd.close(fd.unwrap)
        }
      )
      .void

  /** Whether another process holds an exclusive `flock` on `file`. Returns false when
    * `file` does not exist or is unlocked.
    */
  def isLocked(file: os.Path): IO[Boolean] = IO.blocking {
    Zone.acquire { implicit z =>
      val fd = fcntl.open(toCString(file.toString), fcntl.O_RDWR, 0.toUInt)
      if fd < 0 then false
      else
        try
          if FlockExtern.flock(fd, lockEx | lockNb) == 0 then
            val _ = FlockExtern.flock(fd, lockUn)
            false
          else errno.errno == errno.EWOULDBLOCK || errno.errno == errno.EAGAIN
        finally
          val _ = unistd.close(fd)
    }
  }
