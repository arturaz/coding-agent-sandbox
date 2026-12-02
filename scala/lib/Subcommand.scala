// A program of subcommands (each script is one): the subcommands, and how the program
// runs the one that its first argument names. Also `--help-all` (the install check of
// the package) and `--complete` (Tab completion, lib/Completion.scala).
package agentsandbox.lib

import cats.effect.ExitCode
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import cats.syntax.all.*
import com.monovore.decline.Command

/** A subcommand: its name, what it does, its program, and its command line for
  * completion.
  *
  * @param spec
  *   the command line for completion, from the settings file that the wrapper gives
  *   (None: no settings). None when the subcommand has no completion.
  */
final case class Subcommand(
    name: CommandName,
    summary: Help,
    program: CliArgs => ScriptT[ExitCode],
    spec: Option[Option[os.Path] => ScriptT[CliSpec[?]]] = None
)

object Subcommand:

  /** A command that its wrapper runs (nix/lib/scripts-command.nix, which installs its
    * completion), with completion from its decline `command` and the values of its
    * arguments (`choices`).
    */
  def machine[A](
      name: CommandName,
      summary: Help,
      program: CliArgs => ScriptT[ExitCode],
      command: Command[A],
      choices: Choices = Choices.none
  ) =
    Subcommand(name, summary, program, Some(_ => CliSpec(command, choices).pure[ScriptT].widen))

  /** As [[machine]], for a command whose arguments take their values from its settings
    * (the wrapper gives them to the completion too). `read` reads the settings, and
    * `spec` makes the command line from them (None: without settings).
    */
  def withSettings[C, A](
      name: CommandName,
      summary: Help,
      program: CliArgs => ScriptT[ExitCode],
      read: os.Path => ScriptT[C],
      spec: Option[C] => CliSpec[A]
  ) =
    Subcommand(name, summary, program, Some(file => file.traverse(read).map(spec).widen))

  /** The lines of `usage` for `of`: each name, padded to `width`, and its summary. */
  def lines(of: Vector[Subcommand], width: Int): Help =
    Help(of.map(c => show"  ${c.name.unwrap.padTo(width, ' ')}  ${c.summary}").mkString("\n"))

  /** Runs the subcommand of `all` that `args` name, with the rest of `args`. `--help`
    * and no arguments show `usage`.
    */
  def dispatch(all: Vector[Subcommand], usage: Help, args: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    args.unwrap match
      case List("--help" | "-h") =>
        Output.plain.println(usage.show).await
        ExitCode.Success

      // The package's install check (packages/scala-native.nix): every
      // subcommand's `--help`, to show that each one starts in the native binary.
      case List("--help-all") =>
        all.traverse_(c => c.program(CliArgs(List("--help"))).value.void).await
        ExitCode.Success

      // Tab completion (the shells' completions, nix/lib/scripts-command.nix): the
      // candidates for the last word, one per line. Nothing for a command without a spec.
      // The wrapper of a command with settings gives them first.
      case "--complete" :: name :: rest =>
        val (settings, words) = rest match
          case "--config" :: file :: words => (Some(os.Path(file, os.pwd)), words)
          case words                       => (None, words)
        all.find(_.name.unwrap == name).flatMap(_.spec) match
          case Some(spec) =>
            val candidates = Completion.candidates(spec(settings).await, CliArgs(words))
            candidates.traverse_(c => Output.plain.println(c.show)).await

          case None => ()
        ExitCode.Success

      case name :: rest =>
        all.find(_.name.unwrap == name) match
          case Some(command) => command.program(CliArgs(rest)).await

          case None =>
            Output.plain.errorln(show"Unknown command: $name\n\n$usage").await
            ExitCode.Error

      case Nil =>
        Output.plain.errorln(usage.show).await
        ExitCode.Error
  }
