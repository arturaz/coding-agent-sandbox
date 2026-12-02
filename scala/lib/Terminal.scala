// The controlling terminal: its settings, and waiting for the user.
package agentsandbox.lib

import cats.data.EitherT
import cats.effect.{IO, Resource}
import cats.syntax.all.*

import scala.concurrent.duration.*

object Terminal:

  private val tty = os.Path("/dev/tty")

  /** Whether this program's stdout / stderr is a terminal (`test -t`, which inherits
    * them). If so, a person watches what goes there, not a log or a pipe.
    */
  val stdoutIsTerminal: IO[Boolean] =
    Proc.status(os.proc("test", "-t", "1"), os.pwd, stderr = Proc.devNull).map(_.isSuccess)

  val stderrIsTerminal: IO[Boolean] =
    Proc.status(os.proc("test", "-t", "2"), os.pwd, Proc.devNull).map(_.isSuccess)

  /** Whether this program's stdin is a terminal: then a person types what it reads,
    * not a pipe or a file.
    */
  val stdinIsTerminal: IO[Boolean] =
    IO(scala.scalanative.posix.unistd.isatty(scala.scalanative.posix.unistd.STDIN_FILENO) == 1)

  /** Runs `script` and then puts the terminal's settings (`stty -g`) back as they were
    * before it, also when it fails or is canceled (Ctrl-C). Use it for a command that
    * can ask for a password and turns echo off while it asks, e.g. sops (Go's prompts do
    * not restore echo when killed). Without it, Ctrl-C there leaves a shell that does not
    * show what one types. The settings come back after the command's process has exited
    * (Proc's release waits for it). Without a terminal (no `/dev/tty`), it only runs
    * `script`.
    */
  def restoring[A](script: ScriptT[A]): ScriptT[A] =
    EitherT(settingsRestored.surround(script.value))

  /** The terminal's settings (`stty -g`), put back on release. None without a terminal. */
  private val settingsRestored: Resource[IO, Option[Stdout]] =
    val saved = Proc
      .output(os.proc("stty", "-g"), os.pwd, stdin = tty)
      .map {
        case (status, settings) if status.isSuccess && settings.unwrap.nonEmpty => Some(settings)
        case _                                                                => None
      }
      // E.g. no controlling terminal: /dev/tty cannot be opened.
      .handleError(_ => None)

    def restore(settings: Option[Stdout]): IO[Unit] =
      settings.traverse_(s =>
        Proc.status(os.proc("stty", s.unwrap), os.pwd, stdin = tty).void.handleError(_ => ())
      )
    Resource.make(saved)(restore)

  /** Prints `prompt` to stderr and reads a line from stdin without echo (`stty -echo` on
    * the terminal, its settings put back after, also on Ctrl-C), as a password prompt
    * does. Without a terminal, it only reads the line. "" at the end of input.
    */
  def readSecret(prompt: Message): IO[Secret] =
    settingsRestored.surround(
      for
        _ <- Proc.status(os.proc("stty", "-echo"), os.pwd, stdin = tty).void.handleError(_ => ())
        _ <- IO.blocking(System.err.print(prompt.unwrap))
        line <- IO.blocking(Option(scala.io.StdIn.readLine()).getOrElse(""))
        // The terminal did not echo the Enter either.
        _ <- IO.blocking(System.err.println())
      yield Secret(line)
    )

  /** Prints `question` and ` [y/N] ` (or ` [Y/n] ` when `default` is Yes) to stderr and
    * reads the answer from stdin. Only `y` (or `n`) gives the other answer. Any other
    * text (or Enter alone), or the end of input, is `default`.
    */
  def confirm(question: Message, default: Answer = Answer.No): IO[Answer] =
    val yes = Reply(ReplyKey("y"), Answer.Yes)
    val no = Reply(ReplyKey("n"), Answer.No)
    default match
      case Answer.No  => ask(question, no, Vector(yes))
      case Answer.Yes => ask(question, yes, Vector(no))

  /** Prints `question` and the keys (`default`'s in upper case, e.g. ` [y/N/d] `) to
    * stderr and reads the answer from stdin. A key of `others` gives its value. Any
    * other text (or Enter alone), or the end of input, gives `default`'s value.
    */
  def ask[A](question: Message, default: Reply[A], others: Vector[Reply[A]]): IO[A] =
    val keys = (default.key.unwrap.toUpperCase +: others.map(_.key.unwrap)).mkString("/")
    for
      _ <- IO.blocking(System.err.print(show"${question.unwrap} [$keys] "))
      line <- IO.blocking(Option(scala.io.StdIn.readLine()).getOrElse(""))
    yield others.find(_.key.unwrap == line.trim).fold(default.value)(_.value)

  /** Waits until a line comes on stdin (the user presses Enter), and can be canceled. A
    * blocking read cannot be canceled, so Ctrl-C would not end the program nor run its
    * Resources' releases (tried). So this checks for input every 100 ms. At the end of
    * input (no more input can come), it waits until it is canceled.
    */
  val waitForEnter: IO[Unit] =
    IO.blocking(System.in.available()).flatMap { available =>
      if available > 0 then IO.blocking(scala.io.StdIn.readLine()).void
      else IO.sleep(100.millis) >> waitForEnter
    }

/** The answer to a yes/no question ([[Terminal.confirm]]). */
enum Answer:
  case Yes, No

/** The text that the user types for an answer of [[Terminal.ask]], in lower case. */
object ReplyKey extends TextNewtype
type ReplyKey = ReplyKey.Type

/** An answer of [[Terminal.ask]]: the key that the user types, and what it gives. */
final case class Reply[A](key: ReplyKey, value: A)
