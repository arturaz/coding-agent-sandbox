// Command-line parsing with decline.
package agentsandbox.lib

import cats.{Monoid, Show}
import cats.effect.{ExitCode, IO}
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import cats.syntax.all.*
import com.monovore.decline.{Argument, Command, Opts}
import yantl.Newtype

/** A program's command-line arguments, as given. */
object CliArgs extends Newtype.WithoutValidationOf[List[String]]:

  /** `args` split at the first `--`: the words before it, and the words after it. */
  def split(args: CliArgs): SplitArgs =
    val (own, rest) = args.unwrap.span(_ != "--")
    SplitArgs(CliArgs(own), CliArgs(rest.drop(1)))

type CliArgs = CliArgs.Type

/** A command line split at its first `--` ([[CliArgs.split]]).
  *
  * @param own
  *   The words before `--`: the command's own arguments.
  * @param passed
  *   The words after `--`, for the program that the command runs. Empty without `--`.
  */
final case class SplitArgs(own: CliArgs, passed: CliArgs)

/** An environment variable's name. */
object EnvVar extends TextNewtype
type EnvVar = EnvVar.Type

/** An argument's name in the help and in completion (decline's metavar): `host`, or
  * its values, `switch|boot|...`.
  */
object Metavar extends TextNewtype
type Metavar = Metavar.Type

/** A word of a command line. */
object CliWord extends TextNewtype:
  /** The words of `ws`, as os-lib's `os.proc` takes them (a path, a number, a list). */
  def of(ws: os.Shellable*): Vector[CliWord] = ws.flatMap(_.value).map(CliWord(_)).toVector
type CliWord = CliWord.Type

/** An argument that must be one of `all`, as each shows itself. `what` (e.g. "host")
  * names them in the error, `metavar` in the help. Completion offers them for that
  * metavar ([[choices]]), so an argument made with this one must use decline's default
  * metavar (`Opts.argument[A]()`, with no metavar given).
  */
final case class Choice[A: Show](what: Noun, metavar: Metavar, all: Vector[A]):
  def argument: Argument[A] =
    Argument.from(metavar.unwrap)(value =>
      all.find(_.show == value).toValidNel(show"No $what '$value' (there are: ${all.map(_.show).mkString(", ")}).")
    )

  def choices: Choices = Choices(Map(metavar -> all.map(a => CliWord(a.show))))

object Choice:
  /** Named `what` in the help: for many values, or values that change (hosts, tests). */
  def named[A: Show](what: Noun, all: Seq[A]): Choice[A] = Choice(what, Metavar(what.unwrap), all.toVector)

  /** Its values listed in the help (`a|b|c`): for a few fixed values, e.g. an enum's. */
  def listed[A: Show](what: Noun, all: Seq[A]): Choice[A] =
    Choice(what, Metavar(all.map(_.show).mkString("|")), all.toVector)

/** The values completion offers for arguments, by their metavar. */
final case class Choices(byMetavar: Map[Metavar, Vector[CliWord]])

object Choices:
  val none: Choices = Choices(Map.empty)
  given Monoid[Choices] = Monoid.instance(none, (a, b) => Choices(a.byMetavar ++ b.byMetavar))

/** A script's command line: its decline command, and the values its arguments can
  * take, for completion (Completion.scala).
  */
final case class CliSpec[A](command: Command[A], choices: Choices)

object Cli:

  /** An environment variable that is 1 (`on`) or 0 (`off`, also when unset or empty). */
  def envFlag[A](name: EnvVar, help: Help)(on: A, off: A): Opts[A] =
    envSwitch(name, help)(on, off, unset = off)

  /** An environment variable that is 1 (`on`), 0 (`off`), or unset or empty (`unset`,
    * the script decides).
    */
  def envSwitch[A](name: EnvVar, help: Help)(on: A, off: A, unset: A): Opts[A] =
    Opts
      .env[String](name.unwrap, help.unwrap, "1|0")
      .mapValidated {
        case "1"   => on.validNel
        case "0"   => off.validNel
        case ""    => unset.validNel
        case other => show"$name must be 1 or 0, not '$other'.".invalidNel
      }
      .withDefault(unset)

  /** Parses `args` with `command`. `--help` prints the help and ends the script
    * (exit 0). A parse error prints the help with the errors to stderr (exit 1).
    *
    * decline gives an error for `--help` after an option of the command (for example,
    * `claude-mode --details --help`). Then, if `args` have `--help` before `--`, it
    * shows the command's help. A `--help` after `--` stays an argument (for the program that a
    * command runs).
    *
    * The help has the name of the wrapper (`SCRIPTS_COMMAND`, for example
    * `claude-mode`), not the name of the subcommand (`agent-mode`).
    */
  def parse[A](named: Command[A], args: CliArgs): ScriptT[A] = async[ScriptT] {
    val env = IO(sys.env).await
    val command = env.get("SCRIPTS_COMMAND").filter(_.nonEmpty).fold(named)(self =>
      // `named.options` already has `--help`.
      Command(os.FilePath(self).last, named.header, helpFlag = false)(named.options)
    )
    val asked = args.unwrap.takeWhile(_ != "--").contains("--help")
    command.parse(args.unwrap, env) match
      case Left(help) if help.errors.nonEmpty && asked => command.parse(List("--help"), env)
      case result                                      => result
    match
      case Right(a) => a

      case Left(help) if help.errors.isEmpty =>
        Output.plain.println(help).await
        exit[A](ExitCode.Success).await

      case Left(help) =>
        Output.plain.errorln(help).await
        exit[A](ExitCode.Error).await
  }

/** Whether a command makes its changes, or only shows them (`--dry-run`). */
enum RunMode:
  /** Makes the changes. */
  case Apply
  /** Only shows what it would do (`--dry-run`). */
  case DryRun

object RunMode:
  /** `--dry-run`: [[RunMode.DryRun]], else [[RunMode.Apply]]. */
  val opt: Opts[RunMode] =
    Opts.flag("dry-run", "Only show what it would do.").as(DryRun).withDefault(Apply)
