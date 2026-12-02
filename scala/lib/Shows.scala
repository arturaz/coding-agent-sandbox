// cats' Show for the types that the scripts put into messages. The scripts use the
// `show"..."` interpolator, not `s"..."`, so only a type with a Show (a deliberate
// rendering) can go into a message.
package agentsandbox.lib

import cats.Show

given Show[os.Path] = Show.fromToString
given Show[os.RelPath] = Show.fromToString
given Show[os.SubPath] = Show.fromToString
/** Its message, as `toString` has it (`<class>: <message>`). */
given Show[Throwable] = Show.fromToString
/** ISO 8601, `2026-11-16`. */
given Show[java.time.LocalDate] = Show.fromToString
/** ISO 8601, `2026-11`. */
given Show[java.time.YearMonth] = Show.fromToString
