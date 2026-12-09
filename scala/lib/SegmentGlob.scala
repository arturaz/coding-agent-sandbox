// Patterns of paths by their segments (the parts between `/`): `*` in a segment is any
// text in that segment, and `**` (a whole segment) is zero or more segments. The paths
// of HTTPS requests (`PathPattern` in Http.scala) and the paths of scp's rules
// (`FilePattern` in ScpRule.scala) use them.
package agentsandbox.lib

object SegmentGlob:

  /** Whether the segment `glob` (with `*` as any text) matches the segment `text`. */
  private def segment(glob: String, text: String): Boolean =
    glob.split("\\*", -1).map(java.util.regex.Pattern.quote).mkString("[^/]*").r.matches(text)

  /** Whether the segments `globs` match the segments `texts`, all of them. */
  def matches(globs: List[String], texts: List[String]): Boolean = (globs, texts) match
    case (Nil, Nil) => true

    case ("**" :: rest, _) => matches(rest, texts) || texts.nonEmpty && matches(globs, texts.tail)

    case (glob :: rest, text :: more) => segment(glob, text) && matches(rest, more)

    case _ => false

  /** Whether the segments `a` match every list of segments that the segments `b` match. */
  def subsumes(a: List[String], b: List[String]): Boolean =
    // `*` in `b` becomes NUL (which valid patterns never have): then only a `*` of `a`
    // matches a `*` of `b`.
    def segSubsumes(ga: String, gb: String): Boolean = segment(ga, gb.replace('*', '\u0000'))
    (a, b) match
      case (Nil, Nil) => true

      case ("**" :: rest, _) => subsumes(rest, b) || (b.nonEmpty && subsumes(a, b.tail))

      case (_, "**" :: _) => false

      case (ga :: ra, gb :: rb) => segSubsumes(ga, gb) && subsumes(ra, rb)

      case _ => false
