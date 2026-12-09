// The files of rules with one JSON rule on each line: the saved answers "Always" of a
// dialog, and the answers "for this session". The rules of the commands on remote hosts
// (`SshRule`) and of the copies with scp (`ScpRule`) use them.
package agentsandbox.lib

import cats.effect.IO
import cats.syntax.all.*

object RuleLines:

  /** The rule in `line`. None for an empty line or a `#` line. `what` names the rule in
    * the error.
    */
  def parseLine[R: upickle.default.Reader](line: String, what: Noun): Option[Either[Message, R]] =
    val trimmed = line.trim
    Option.unless(trimmed.isEmpty || trimmed.startsWith("#"))(
      scala.util
        .Try(upickle.default.read[R](trimmed))
        .toEither
        .leftMap(e => msg"Not $what ($trimmed): ${String.valueOf(e.getMessage)}.")
    )

  /** The lines of a file of rules. */
  def parseAll[R: upickle.default.Reader](text: String, what: Noun): Vector[Either[Message, R]] =
    text.linesIterator.toVector.flatMap(parseLine[R](_, what))

  /** The rules in `file`, without the lines that are not rules. Nothing when there is
    * no file.
    */
  def readFile[R: upickle.default.Reader](file: os.Path, what: Noun): IO[Vector[R]] =
    Files.readIfExists(file).map(_.toVector.flatMap(parseAll[R](_, what)).collect { case Right(rule) => rule })

  /** Adds `rule` as one line at the end of `file` (mode 0600). */
  def save[R: upickle.default.Writer](file: os.Path, rule: R): IO[Unit] =
    Files.appendPrivate(file, show"${upickle.default.write(rule)}\n")

  /** The answer of the rules that cover a request. A deny rule wins. None: no rule
    * covers it.
    */
  def decide(answers: Vector[RuleAnswer]): Option[RuleAnswer] =
    if answers.contains(RuleAnswer.Deny) then Some(RuleAnswer.Deny) else answers.headOption
