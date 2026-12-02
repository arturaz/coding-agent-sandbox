// Newtypes for text and numbers with a meaning (no raw String or Int in a signature):
// the helper traits, and the kinds of text every script has (messages, nouns, help,
// secrets).
package agentsandbox.lib

import cats.Show
import yantl.Newtype

/** A newtype over text, shown as it is (cats' Show, for `show"..."`) and read and
  * written by upickle as a JSON string.
  */
trait TextNewtype extends Newtype.WithoutValidationOf[String]:
  given Show[Type] = Show.show(_.unwrap)
  given upickle.default.ReadWriter[Type] = upickle.default.readwriter[String].bimap(_.unwrap, apply)

/** A newtype over a whole number, shown as it is and read and written by upickle as a
  * JSON number.
  */
trait IntNewtype extends Newtype.WithoutValidationOf[Int]:
  given Show[Type] = Show.show(_.unwrap.toString)
  given upickle.default.ReadWriter[Type] = upickle.default.readwriter[Int].bimap(_.unwrap, apply)

/** A message for a person: an error, a warning, a line of a report. Messages end with
  * a period, so more sentences can be appended. Made with `msg"..."`.
  */
object Message extends TextNewtype:
  extension (message: Message)
    /** With `more` appended: a message's continuation on the next source line. */
    def +(more: String): Message = Message(message.unwrap + more)
type Message = Message.Type

extension (context: StringContext)
  /** A [[Message]], interpolated like cats' `show"..."` (only what has a Show). */
  def msg(args: Show.Shown*): Message = Message(context.s(args*))

/** A noun (phrase) naming something in messages, e.g. "host", "hosts", "the backup
  * password".
  */
object Noun extends TextNewtype
type Noun = Noun.Type

/** A command-line option's or command's help text. */
object Help extends TextNewtype
type Help = Help.Type

/** A secret: a password, a private key. No Show, so it cannot slip into a message.
  * `unwrap` it where it has to go (a process's input, a configuration).
  */
object Secret extends Newtype.WithoutValidationOf[String]
type Secret = Secret.Type
