// Running a script: its entry point, and stopping it with a message.
package agentsandbox.lib

import _root_.cps.*
import cats.data.EitherT
import cats.effect.{ExitCode, FiberIO, IO, IOApp, Outcome, OutcomeIO, Resource}
import cats.effect.std.Console
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all.*
import scala.concurrent.duration.Duration
import yantl.AsString

/** Why a script stops before its end. It is not an exception: whatever can stop the
  * script is a [[ScriptT]] (`EitherT[IO, ScriptError, A]`), written in direct style:
  * `async[ScriptT] { ... }` with `.await` on a [[ScriptT]] or a plain `IO`
  * (dotty-cps-async, through the conversion below). A thrown exception is a defect (a
  * bug, or something that no one expected, e.g. a failed file operation). It ends the
  * script with a stack trace.
  */
sealed trait ScriptError

/** `error: <message>` on stderr, exit code `code`. */
final case class Fail(message: Message, code: ExitCode = ExitCode.Error) extends ScriptError

/** Exit code `code`, with no more text (the script already said what was wrong). */
final case class Exit(code: ExitCode) extends ScriptError

/** A step that can stop the script. */
type ScriptT[A] = EitherT[IO, ScriptError, A]

/** A plain `IO` inside `async[ScriptT]` (it cannot stop the script). */
given CpsMonadConversion[IO, ScriptT] with
  def apply[A](io: IO[A]): ScriptT[A] = EitherT.liftF(io)

/** Stops the script with `error: <message>`. */
def fail[A](message: Message): ScriptT[A] = EitherT.leftT(Fail(message))

/** Stops the script with exit code `code`, with no more text. */
def exit[A](code: ExitCode): ScriptT[A] = EitherT.leftT(Exit(code))

/** Stops the script with `error: <message>` unless `condition` holds. */
def failUnless(condition: Boolean)(message: => Message): ScriptT[Unit] =
  EitherT.cond(condition, (), Fail(message))

/** Stops the script with exit code `code` unless it is 0 (the program that exited with
  * it already said what was wrong).
  */
def exitUnlessSuccess(code: ExitCode): ScriptT[Unit] =
  EitherT.cond[IO](code == ExitCode.Success, (), Exit(code): ScriptError)

/** yantl's errors (ValidatorRule's, ours) say what is wrong in their `toString`. */
given [A]: AsString[A] = AsString.fromToString

extension [A](either: Either[Message, A])
  /** The value, or a [[Fail]] with the error. */
  def orFail: ScriptT[A] = EitherT.fromEither(either.leftMap(Fail(_)))

extension [A](resource: Resource[IO, A])
  /** The resource, used in a [[ScriptT]] (e.g. `.use` with a step that can stop the
    * script). The script releases it also when it stops.
    */
  def inScript: Resource[ScriptT, A] = resource.mapK(EitherT.liftK[IO, ScriptError])

extension [A](io: IO[A])
  /** As a [[ScriptT]] that never fails (outside an `async` block, which converts it
    * automatically).
    */
  def liftToScript: ScriptT[A] = EitherT.liftF(io)

extension [A](script: ScriptT[A])
  /** Runs `script` and `other` at the same time and gives both results. When one of
    * them stops the script, this cancels the other one and stops with the same error.
    */
  def alongside[B](other: ScriptT[B]): ScriptT[(A, B)] =
    // racePair gives the outcome of the one that ends first (embedNever: its value, or
    // its exception again) and the fiber of the other one. That fiber is canceled also
    // when this is (Ctrl-C) or fails with an exception.
    def rest[X, Y](first: OutcomeIO[Either[ScriptError, X]], fiber: FiberIO[Either[ScriptError, Y]])(
        pair: (X, Y) => (A, B)
    ): IO[Either[ScriptError, (A, B)]] =
      first.embedNever
        .flatMap {
          case Left(error) => fiber.cancel.as(error.asLeft)
          case Right(x)    => fiber.joinWithNever.map(_.map(y => pair(x, y)))
        }
        .guaranteeCase {
          case Outcome.Succeeded(_) => IO.unit
          case _                    => fiber.cancel
        }

    val both: IO[Either[ScriptError, (A, B)]] =
      IO.racePair(script.value, other.value).flatMap {
        case Left((first, otherFiber))   => rest(first, otherFiber)((a, b) => (a, b))
        case Right((scriptFiber, first)) => rest(first, scriptFiber)((b, a) => (a, b))
      }
    EitherT(both)

  /** Prints a [[Fail]]'s message now (`error: <message>`) and turns it into an
    * [[Exit]] with its code. Use it to say why before something else prints (e.g. a
    * finalizer's output).
    */
  def reported: ScriptT[A] =
    script.leftSemiflatMap {
      case Fail(message, code) => printError(message).as(Exit(code))
      case exit: Exit          => IO.pure(exit)
    }

  /** A [[Fail]]'s message through `f`, e.g. to add what the failure leaves behind.
    * Messages end with a period, so `f` can add sentences after them.
    */
  def failMessage(f: Message => Message): ScriptT[A] =
    script.leftMap {
      case Fail(message, code) => Fail(f(message), code)
      case exit: Exit          => exit
    }

  /** For a step that the script can do without: its value, or `None` after a
    * `warning:` with a [[Fail]]'s message (an [[Exit]]'s program already said why).
    */
  def orWarn: IO[Option[A]] =
    script.value.flatMap {
      case Right(value)           => IO.pure(Some(value))
      case Left(Fail(message, _)) => warn(message).as(None)
      case Left(_: Exit)          => IO.pure(None)
    }

  /** An [[Exit]] (its program already said why) as a [[Fail]] that says `message`,
    * with the same code. Use it when a caller has more to say (add [[failMessage]]
    * after it to say more to both).
    */
  def exitAsFail(message: => Message): ScriptT[A] =
    script.leftMap {
      case Exit(code) => Fail(message, code)
      case fail: Fail => fail
    }

/** `error: <message>` on stderr. */
def printError(message: Message): IO[Unit] = Console[IO].errorln(show"error: $message")

/** `warning: <message>` on stderr. */
def warn(message: Message): IO[Unit] = Console[IO].errorln(show"warning: $message")

/** What the program does now, dim on stderr: for a step that takes a moment, before the
  * user sees a result. Only when stderr goes to a terminal: a pipe or a file (an editor
  * that runs the program) gets nothing.
  */
def progress(message: Message): IO[Unit] =
  Console[IO].errorln(message.styledError(Style.Dim)).whenA(Output.errorToTerminal)

/** A program's entry point (its `Commands.scala`). A [[Fail]] ends it with
  * its message, an [[Exit]] with its code.
  */
trait ScriptApp extends IOApp:
  def program(args: CliArgs): ScriptT[ExitCode]

  /** Disables the CPU starvation check of cats-effect. These commands are CLI tools
    * and session helpers, not async servers. Under host load or after suspend, the
    * check prints a warning to stderr. That warning appears in agent sessions or
    * mixes into socket replies.
    */
  override protected def runtimeConfig: IORuntimeConfig =
    super.runtimeConfig.copy(cpuStarvationCheckInitialDelay = Duration.Inf)

  final override def run(args: List[String]): IO[ExitCode] =
    program(CliArgs(args)).value.flatMap {
      case Right(code)               => IO.pure(code)
      case Left(Fail(message, code)) => printError(message).as(code)
      case Left(Exit(code))          => IO.pure(code)
    }
