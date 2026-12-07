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
    else quoteAlways(word)

  /** `word` in single quotes, also when it needs none: a shell reads it as it is. A
    * shell other than sh reads some unquoted words (zsh's `=ls`).
    */
  private def quoteAlways(word: String): String = "'" + word.replace("'", "'\\''") + "'"

  /** `words`, each in single quotes, also when it needs none, joined with spaces. */
  def ofAllQuoted(words: Vector[CliWord]): CommandLine = CommandLine(words.map(w => quoteAlways(w.unwrap)).mkString(" "))

  /** Where the reader of [[words]] is in the text. */
  private enum Reading:
    case Outside

    /** After `\` outside quotes: the next character is text. */
    case Escaped

    case InSingle

    case InDouble

    /** After `\` in double quotes. */
    case EscapedInDouble

  /** The words before the reader, the word that it reads now (None: between words), and
    * where it is.
    */
  private final case class SplitState(done: Vector[CliWord], word: Option[String], reading: Reading):
    def add(text: String, next: Reading): SplitState = SplitState(done, Some(word.getOrElse("") + text), next)

  extension (line: CommandLine)
    /** The words of `line` as a POSIX shell splits them, with only quotes and `\`: in
      * single quotes all is text, in double quotes `\` escapes only `"`, `\`, `$` and
      * a backquote, and outside quotes `\` escapes the next character. It expands
      * nothing (no `$`, `*` or `~`). Fails on a quote that has no end, or on `\` at
      * the end.
      */
    def words: Either[Message, Vector[CliWord]] =
      val end = line.unwrap.foldLeft(SplitState(Vector.empty, None, Reading.Outside)) { (st, c) =>
        st.reading match
          case Reading.Escaped => st.add(c.toString, Reading.Outside)

          case Reading.InSingle => if c == '\'' then st.add("", Reading.Outside) else st.add(c.toString, Reading.InSingle)

          case Reading.InDouble =>
            if c == '"' then st.add("", Reading.Outside)
            else if c == '\\' then st.add("", Reading.EscapedInDouble)
            else st.add(c.toString, Reading.InDouble)

          case Reading.EscapedInDouble =>
            st.add(if "\"\\$`".contains(c) then c.toString else "\\" + c, Reading.InDouble)

          case Reading.Outside =>
            if c == '\'' then st.add("", Reading.InSingle)
            else if c == '"' then st.add("", Reading.InDouble)
            else if c == '\\' then st.add("", Reading.Escaped)
            else if c.isWhitespace then SplitState(st.done ++ st.word.map(CliWord(_)), None, Reading.Outside)
            else st.add(c.toString, Reading.Outside)
      }
      end.reading match
        case Reading.Outside => Right(end.done ++ end.word.map(CliWord(_)))

        case Reading.InSingle | Reading.InDouble | Reading.EscapedInDouble => Left(msg"A quote has no end.")

        case Reading.Escaped => Left(msg"The text ends with \\.")
type CommandLine = CommandLine.Type
