// Tab completion of the scripts' command lines: what the word under the cursor can be. It
// comes from the script's decline command (its shape, DeclineShape.scala) and the values
// that its arguments take (CliSpec's choices). The completions of the shells
// (nix/lib/scripts-command.nix) ask for it: `<program> --complete <command> <words...>`
// (Subcommand.scala).
package agentsandbox.lib

import cats.Monoid
import cats.syntax.all.*
import com.monovore.decline.DeclineShape

/** An option's name, with its dashes: `--build-on`, `-f`. */
object OptionName extends TextNewtype
type OptionName = OptionName.Type

/** An option: its names, and its value's metavar if it takes a value. */
final case class CliOption(names: Vector[OptionName], value: Option[Metavar])

/** Whether a positional argument takes one word or all the rest. */
enum Repeats:
  case Once, Many

final case class Positional(metavar: Metavar, repeats: Repeats)

final case class CliSubcommand(name: CommandName, shape: CliShape)

/** A command line's shape: its options, positional arguments (in order) and
  * subcommands. Alternatives (decline's `orElse`) are merged, so completion offers what
  * any of them takes.
  */
final case class CliShape(
    options: Vector[CliOption],
    positionals: Vector[Positional],
    subcommands: Vector[CliSubcommand]
):
  def option(name: OptionName): Option[CliOption] = options.find(_.names.contains(name))

object CliShape:
  val empty: CliShape = CliShape(Vector.empty, Vector.empty, Vector.empty)

  given Monoid[CliShape] = Monoid.instance(
    empty,
    (a, b) => CliShape(a.options ++ b.options, a.positionals ++ b.positionals, a.subcommands ++ b.subcommands)
  )

object Completion:

  /** What the last of `words` (the one under the cursor, possibly empty) can be, after
    * the words before it: an option's value, an option (when it starts with `-`), a
    * subcommand, or the next positional argument. Only arguments with choices get
    * values. For the others it is empty (the shell then completes file names).
    */
  def candidates(spec: CliSpec[?], words: CliArgs): Vector[CliWord] =
    val typed = words.unwrap.map(CliWord(_))
    val current = typed.lastOption.getOrElse(CliWord(""))
    val start = Walk(DeclineShape.of(spec.command), Expecting.Anything)
    val walk = typed.dropRight(1).foldLeft(start)(_.step(_))
    walk.offers(current, spec.choices).filter(_.unwrap.startsWith(current.unwrap)).distinct

  /** What the next word is. */
  private enum Expecting:
    /** An option, a subcommand or a positional argument. */
    case Anything
    /** The value of the option before it. */
    case Value(metavar: Metavar)
    /** Only positional arguments (after `--`). */
    case Positionals

  /** Where the words so far lead: the (sub)command's shape, its positional arguments
    * that are still to come, and what the next word is.
    */
  private final case class Walk(shape: CliShape, positionals: Vector[Positional], expecting: Expecting):

    /** Subcommands come after the positional arguments before them (decline's
      * `(host, subcommands)` takes the host first). So they come only after the user
      * gives those.
      */
    def subcommands: Vector[CliSubcommand] =
      if positionals.exists(_.repeats == Repeats.Once) then Vector.empty else shape.subcommands

    def positional: Walk = positionals.headOption match
      case Some(Positional(_, Repeats.Many)) => this
      case _                                 => copy(positionals = positionals.drop(1))

    def step(word: CliWord): Walk = expecting match
      case Expecting.Value(_)    => copy(expecting = Expecting.Anything)
      case Expecting.Positionals => positional

      case Expecting.Anything =>
        word.unwrap match
          case "--"                                     => copy(expecting = Expecting.Positionals)
          case w if w.startsWith("--") && w.contains('=') => this
          case w if w.startsWith("--") => expectingValueOf(OptionName(w)).fold(this)(m => copy(expecting = Expecting.Value(m)))

          case w if w.startsWith("-") && w.length > 1 =>
            // Short options together (`-sf`): an option that takes a value takes the rest
            // of the word, or the next word if it is the last.
            val names = w.drop(1).toVector.map(c => OptionName(show"-${c.toString}"))

            names.indexWhere(expectingValueOf(_).isDefined) match
              case last if last == names.size - 1 =>
                expectingValueOf(names(last)).fold(this)(m => copy(expecting = Expecting.Value(m)))
              case _ => this

          case w =>
            subcommands.find(_.name.unwrap == w) match
              case Some(sub) => Walk(sub.shape, sub.shape.positionals, Expecting.Anything)
              case None      => positional

    def offers(current: CliWord, choices: Choices): Vector[CliWord] =
      def valuesOf(metavar: Metavar) = choices.byMetavar.getOrElse(metavar, Vector.empty)
      val nextPositional = positionals.headOption.toVector.flatMap(p => valuesOf(p.metavar))

      expecting match
        case Expecting.Value(metavar) => valuesOf(metavar)
        case Expecting.Positionals    => nextPositional

        case Expecting.Anything if current.unwrap.startsWith("-") =>
          shape.options.flatMap(_.names).map(n => CliWord(n.unwrap))
        case Expecting.Anything => subcommands.map(s => CliWord(s.name.unwrap)) ++ nextPositional

    private def expectingValueOf(name: OptionName): Option[Metavar] = shape.option(name).flatMap(_.value)

  private object Walk:
    def apply(shape: CliShape, expecting: Expecting): Walk = Walk(shape, shape.positionals, expecting)
