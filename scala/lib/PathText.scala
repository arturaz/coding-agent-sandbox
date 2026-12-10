// Paths for a person to read: the hashes of the Nix store in short, and the end that
// two paths share only once.
package agentsandbox.lib

import scala.util.matching.Regex

/** The text of a path, absolute or relative (as `readlink` gives it), for a person to
  * read.
  */
object PathText extends TextNewtype:
  /** The hash of a path in the Nix store: its first characters (group 1), then the
    * others. Nix's base-32 has no `e`, `o`, `u` and `t`.
    */
  private val storeHash = "/nix/store/([0-9a-df-np-sv-z]{8})[0-9a-df-np-sv-z]{24}-".r

  extension (path: PathText)
    /** With only the first characters of each hash of the Nix store, then `…`. They are
      * sufficient to see that two paths are different.
      */
    def shortStoreHashes: PathText =
      PathText(storeHash.replaceAllIn(path.unwrap, m => Regex.quoteReplacement("/nix/store/" + m.group(1) + "…-")))
type PathText = PathText.Type

/** Two paths without the end that they share, when they share 2 or more segments.
  *
  * @param first
  *   The first path. When `sharedEnd` is set, without that end, and with `/…` in its
  *   place.
  * @param second
  *   The same for the second path.
  * @param sharedEnd
  *   The segments at the end of the two paths that are the same. None when they share
  *   fewer than 2 segments: then the paths are complete.
  */
final case class PathPair(first: PathText, second: PathText, sharedEnd: Option[PathText])

object PathPair:
  /** `first` and `second`, with the end that they share only once (`sharedEnd`). */
  def of(first: PathText, second: PathText): PathPair =
    val a = first.unwrap.split('/').toVector
    val b = second.unwrap.split('/').toVector
    val shared = a.reverseIterator.zip(b.reverseIterator).takeWhile((x, y) => x == y).size

    // At least one segment stays in each path, so that `/…` follows something.
    val cut = math.min(shared, math.min(a.length, b.length) - 1)
    if cut < 2 then PathPair(first, second, None)
    else
      PathPair(
        PathText(a.dropRight(cut).mkString("/") + "/…"),
        PathText(b.dropRight(cut).mkString("/") + "/…"),
        Some(PathText(a.takeRight(cut).mkString("/")))
      )
