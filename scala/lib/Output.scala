// What the scripts print: each line that goes to a terminal starts with the time (bold,
// in color). Text in the styles of a terminal (colors, bold), only on a terminal.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import java.nio.charset.Charset
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.CInt

/** This process's stdout or stderr. */
private enum Stream(val fd: CInt):
  case Out extends Stream(unistd.STDOUT_FILENO)
  case Err extends Stream(unistd.STDERR_FILENO)

/** A text style of a terminal: its code of ANSI's Select Graphic Rendition. */
enum Style(val sgr: Int):
  case Bold extends Style(1)
  case Dim extends Style(2)
  case Red extends Style(31)
  case Green extends Style(32)
  case Yellow extends Style(33)
  case Magenta extends Style(35)
  case Cyan extends Style(36)

/** Text with the codes of a terminal's styles in it (`styled`). */
object Styled extends TextNewtype
type Styled = Styled.Type

extension [A: Show](a: A)
  /** `a` in `styles` when standard output goes to a terminal and `NO_COLOR` is not set
    * (https://no-color.org). Else `a` as it is, for a pipe or a file.
    */
  def styled(styles: Style*): Styled = Styled(Output.inStyle(Stream.Out, a.show, styles))

  /** As `styled`, for text that goes to standard error (a warning, a prompt). */
  def styledError(styles: Style*): Styled = Styled(Output.inStyle(Stream.Err, a.show, styles))

object Output:

  /** The console without times, for text that is not a log line: `--help`, usage,
    * Tab completion's candidates.
    */
  val plain: Console[IO] = Console.make[IO]

  /** The streams that go to a terminal. Output into a pipe or a file (e.g. the
    * journal, which records the time itself) gets no times.
    */
  private val toTerminal: Set[Stream] = Stream.values.filter(s => unistd.isatty(s.fd) == 1).toSet

  /** Whether stderr goes to a terminal. */
  val errorToTerminal: Boolean = toTerminal.contains(Stream.Err)

  /** Whether stdout goes to a terminal. */
  val outToTerminal: Boolean = toTerminal.contains(Stream.Out)

  private val timeFormat = java.time.format.DateTimeFormatter.ofPattern("'['HH:mm:ss:SSS']'")

  /** Whether `NO_COLOR` is set (https://no-color.org): then no styles. */
  private val noColor: Boolean = sys.env.get("NO_COLOR").exists(_.nonEmpty)

  /** `text` in `styles` (ANSI codes), if `stream` goes to a terminal and `noColor` is
    * false. Else `text` as it is.
    */
  private[lib] def inStyle(stream: Stream, text: String, styles: Seq[Style]): String =
    if noColor || styles.isEmpty || !toTerminal.contains(stream) then text
    else show"\u001b[${styles.map(_.sgr).mkString(";")}m$text\u001b[0m"

  /** `a`, with `[HH:mm:ss:SSS] ` at the start of each line, if `stream` goes to a terminal. */
  private[lib] def stamped[A: Show](stream: Stream, a: A): IO[String] =
    if !toTerminal.contains(stream) then IO.pure(a.show)
    else
      LocalClock.now.map { now =>
        val time = inStyle(stream, now.format(timeFormat), Seq(Style.Bold, Style.Cyan))
        a.show.linesIterator.map(line => show"$time $line").mkString("\n")
      }

/** The scripts' console: `println` and `errorln` start each line with the time when
  * they go to a terminal ([[Output.stamped]]). `print` and `error` (no line end, e.g. a
  * prompt) are as they are. In the lexical scope (in `agentsandbox.lib`, or through
  * `import agentsandbox.lib.given`), it comes before the console of cats-effect.
  */
given Console[IO] with
  def readLineWithCharset(charset: Charset): IO[String] = Output.plain.readLineWithCharset(charset)
  def print[A](a: A)(using Show[A]): IO[Unit] = Output.plain.print(a)
  def println[A](a: A)(using Show[A]): IO[Unit] = Output.stamped(Stream.Out, a).flatMap(Output.plain.println(_))
  def error[A](a: A)(using Show[A]): IO[Unit] = Output.plain.error(a)
  def errorln[A](a: A)(using Show[A]): IO[Unit] = Output.stamped(Stream.Err, a).flatMap(Output.plain.errorln(_))
