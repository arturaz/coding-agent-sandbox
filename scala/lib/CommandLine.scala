// A command line for a POSIX shell, with each word quoted.
package agentsandbox.lib

/** A command line for a POSIX shell, e.g. for ssh to run. It is shell code as it is
  * (`CommandLine("cat x 2>/dev/null")`), or quoted words ([[CommandLine.of]]).
  */
object CommandLine extends TextNewtype:

  /** `words`, each quoted (as bash's `printf %q` does), joined with spaces. */
  def of(words: os.Shellable*): CommandLine =
    CommandLine(words.flatMap(_.value).map(quote).mkString(" "))

  /** `proc`'s words, quoted, e.g. a command for ssh to run on another machine. */
  def of(proc: os.proc): CommandLine = CommandLine(proc.commandChunks.map(quote).mkString(" "))

  private def quote(word: String): String =
    if word.nonEmpty && word.forall(c => c.isLetterOrDigit || "@%+=:,./_-".contains(c)) then word
    else "'" + word.replace("'", "'\\''") + "'"
type CommandLine = CommandLine.Type
