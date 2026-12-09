// A copy with scp to or from a host of `--scp` (or of `--ssh-linux` and `--ssh-macos`):
// what `scp` in the sandbox (agent-scp) sends to agent-host-command outside it, which
// asks the user and then lets only this copy through (SftpFilter.scala). See
// docs/agent-sandbox.md.
package agentsandbox.lib

import cats.Show
import cats.syntax.all.*

/** The direction of a copy. */
enum ScpDirection derives upickle.default.ReadWriter:
  /** From the sandbox to the host. */
  case Upload

  /** From the host to the sandbox. */
  case Download

object ScpDirection:
  given Show[ScpDirection] = Show.show {
    case Upload => "upload"

    case Download => "download"
  }

  def ofWord(word: String): Option[ScpDirection] = values.find(_.show == word)

/** Whether a copy takes a directory with all that it contains (`scp -r`). */
enum ScpRecursion derives upickle.default.ReadWriter:
  case Single

  case Recursive

object ScpRecursion:
  def of(recursive: Boolean): ScpRecursion = if recursive then Recursive else Single

  extension (recursion: ScpRecursion)
    def isRecursive: Boolean = recursion match
      case Recursive => true

      case Single => false

/** Whether a copy keeps the times and the mode of the files (`scp -p`). */
enum ScpPreserve derives upickle.default.ReadWriter:
  case Default

  case Preserve

/** A path on the remote host, as the dialog and the rules show it: `~` (the home of the
  * user on the host), `~/<path>`, or an absolute path. No `.` or `..` part, no empty
  * part, no control character, and no character of a glob (`*?[]\`): the path is not
  * a pattern, and it means the same to scp and to the dialog.
  */
object RemotePath
    extends MatchingText(
      {
        // A character of a part, and the same but not `.`. Scala Native's regular
        // expressions (RE2) have no lookahead: a part that is not `.` or `..` starts
        // with another character, with `.` and another, or with `..` and more.
        val c = """[^/\x00-\x1f\x7f*?\[\]\\]"""
        val d = """[^/.\x00-\x1f\x7f*?\[\]\\]"""
        // Plain strings: an interpolator would read the backslashes.
        val part = "(?:" + d + c + "*|" + """\.""" + d + c + "*|" + """\.\.""" + c + "+)"
        ("~|/|~?(?:/" + part + ")+").r
      },
      Noun("a remote path (~, ~/<path> or /<path>, without . or .. or a glob)")
    ):

  /** The path of an argument of scp after `<host>:`: empty is the home, a path that
    * does not start with `/` or `~/` is in the home. A `/` at the end goes away.
    */
  def ofArgument(text: String): Either[Message, RemotePath] =
    val noSlash = text.reverse.dropWhile(_ == '/').reverse
    val trimmed = if noSlash.isEmpty && text.nonEmpty then "/" else noSlash
    val inHome =
      if trimmed.isEmpty || trimmed == "~" then "~"
      else if trimmed.startsWith("/") || trimmed.startsWith("~/") then trimmed
      else if trimmed.startsWith("~") then trimmed // `~user`: the parse refuses it.
      else show"~/$trimmed"
    parse(inHome)

  extension (path: RemotePath)
    /** The path for the SFTP server, which starts in the home of the user. */
    def sftp: SftpPath = path.unwrap match
      case "~" => SftpPath(".")

      case home if home.startsWith("~/") => SftpPath(home.stripPrefix("~/"))

      case absolute => SftpPath(absolute)
type RemotePath = RemotePath.Type

/** One end of a copy, as an argument of scp gives it. */
enum ScpEnd:
  case Local(path: String)

  case Remote(host: SshDestination, path: RemotePath)

object ScpEnd:
  /** An argument of scp: `<host>:<path>` when it has a `:` before any `/`, as scp reads
    * it. Else a local path (`./a:b` for a file with a `:`).
    */
  def of(arg: String): Either[Message, ScpEnd] =
    arg.indexOf(':') match
      case colon if colon >= 0 && !arg.take(colon).contains('/') =>
        (SshDestination.parse(arg.take(colon)), RemotePath.ofArgument(arg.drop(colon + 1))).mapN(Remote(_, _))

      case _ => Right(Local(arg))

/** A copy that the agent asks for.
  *
  * @param local
  *   The absolute path in the sandbox. The sandbox decides what scp can read and write
  *   there. The dialog shows it, and the rules match it.
  * @param remote
  *   The path on `host`: for an upload, the file or the directory that gets the copy.
  */
final case class ScpRequest(
    host: SshDestination,
    direction: ScpDirection,
    recursion: ScpRecursion,
    preserve: ScpPreserve,
    local: os.Path,
    remote: RemotePath
) derives upickle.default.ReadWriter:

  /** The copy for a person, in one line: `upload -r /a/b -> host:~/c`. */
  def line: String =
    val r = if recursion.isRecursive then " -r" else ""
    direction match
      case ScpDirection.Upload => show"$direction$r $local -> $host:$remote"

      case ScpDirection.Download => show"$direction$r $host:$remote -> $local"

object ScpRequest:

  /** The copy of scp's arguments `source` and `target`, with the local path in `cwd`.
    * One end is local, the other on a host. The last part of the local path of an
    * upload is a name: scp names the copy after it, and the filter of the host lets
    * only that name through.
    */
  def of(
      source: String,
      target: String,
      recursion: ScpRecursion,
      preserve: ScpPreserve,
      cwd: os.Path
  ): Either[Message, ScpRequest] =
    def named(path: String): Either[Message, os.Path] =
      val name = path.reverse.dropWhile(_ == '/').reverse.split('/').lastOption.getOrElse("")
      Either.cond(
        name.nonEmpty && name != "." && name != "..",
        os.Path(path, cwd),
        msg"scp: give the local file or directory by its name, not as $path."
      )
    (ScpEnd.of(source), ScpEnd.of(target)).tupled.flatMap {
      case (ScpEnd.Local(from), ScpEnd.Remote(host, to)) =>
        named(from).map(ScpRequest(host, ScpDirection.Upload, recursion, preserve, _, to))

      case (ScpEnd.Remote(host, from), ScpEnd.Local(to)) =>
        Right(ScpRequest(host, ScpDirection.Download, recursion, preserve, os.Path(to, cwd), from))

      case (ScpEnd.Local(_), ScpEnd.Local(_)) => Left(msg"scp: both paths are local. Use cp.")

      case (ScpEnd.Remote(_, _), ScpEnd.Remote(_, _)) =>
        Left(msg"scp: both paths are on a host. Copy from one host to the sandbox, then to the other host.")
    }
