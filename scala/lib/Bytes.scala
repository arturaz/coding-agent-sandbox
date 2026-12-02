// Sizes in bytes: disk writes, memory.
package agentsandbox.lib

import cats.Show
import yantl.Newtype

/** A number of bytes, shown in GiB. */
object Bytes extends Newtype.WithoutValidationOf[Long]:
  val zero: Bytes = Bytes(0)
  given Show[Bytes] = Show.show(b => String.format("%.2f GiB", b.unwrap.toDouble / 1073741824))
  given upickle.default.Reader[Bytes] = upickle.default.reader[Long].map(apply)
type Bytes = Bytes.Type
