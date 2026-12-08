// The parts of an HTTP request that the sandbox's rules and dialogs name, and the
// match of a path with a pattern of nono's request rules.
package agentsandbox.lib

/** An HTTP method: `GET`. */
object HttpMethodName extends TextNewtype
type HttpMethodName = HttpMethodName.Type

/** A domain that nono's proxy lets through: `api.anthropic.com`. */
object ProxyDomain extends TextNewtype
type ProxyDomain = ProxyDomain.Type

/** The path of a request, as the client sent it, maybe with a query: `/v1/log?a=b`. */
object UrlPath extends TextNewtype
type UrlPath = UrlPath.Type

/** The paths of a request that the proxy lets through: `*` is any text in one segment,
  * `**` (a whole segment) is zero or more segments. As in nono's request rules.
  */
object PathPattern extends TextNewtype:
  /** The pattern for all paths. */
  val all: PathPattern = PathPattern("/**")

  /** `text` as a pattern, or why it is not one. nono's patterns are globs. This
    * accepts only `*` and `**` of them, and refuses the other glob characters. The Nix
    * option `approvals.rules` has the same check (`pathPattern` in approvals.nix).
    */
  def parse(text: String): Either[Message, PathPattern] =
    val trimmed = text.trim
    val segments = trimmed.split('/').toVector.drop(1)
    if !trimmed.startsWith("/") then Left(msg"A path starts with /.")
    else if trimmed.exists(c => c.isWhitespace || c.isControl) then Left(msg"A path has no spaces.")
    else if trimmed.exists(c => "?#[]{}\"\\".contains(c)) then Left(msg"A path has only `*` and `**` as wildcards, no ?, #, [, ], {, }, quote or backslash.")
    else if segments.exists(s => s.contains("**") && s != "**") then Left(msg"`**` is a whole segment: /a/**/b, not /a**.")
    else Right(PathPattern(trimmed))

type PathPattern = PathPattern.Type

/** One allowed request on a domain in nono's proxy (`allow_domain` in network.nix). */
final case class Endpoint(method: HttpMethodName, path: PathPattern) derives upickle.default.Reader

/** A domain and its allowed requests in nono's proxy (`allow_domain` in network.nix). */
final case class DomainAccess(domain: ProxyDomain, endpoints: Vector[Endpoint]) derives upickle.default.Reader

extension (pattern: PathPattern)
  /** Whether `path` matches `pattern`, as nono compares them: without the query and
    * without a trailing `/`. A path with an encoded `/`, `\` or `.`, or with a `.` or
    * `..` segment, never matches: nono's proxy refuses such a path on a domain with
    * request rules, and a server can read it differently. Percent escapes are not
    * decoded: a pattern matches them as text. Thus a pattern does not match more than
    * nono's rule would.
    */
  def matches(path: UrlPath): Boolean =
    val raw = path.unwrap.takeWhile(c => c != '?' && c != '#')
    val ambiguous = Vector("%2f", "%5c", "%2e").exists(raw.toLowerCase.contains)
    val segments = raw.split('/').toList.filter(_.nonEmpty)
    val parts = pattern.unwrap.split('/').toList.filter(_.nonEmpty)
    def segment(glob: String, text: String): Boolean =
      glob.split("\\*", -1).map(java.util.regex.Pattern.quote).mkString("[^/]*").r.matches(text)
    def go(globs: List[String], texts: List[String]): Boolean = (globs, texts) match
      case (Nil, Nil) => true

      case ("**" :: rest, _) => go(rest, texts) || texts.nonEmpty && go(globs, texts.tail)

      case (glob :: rest, text :: more) => segment(glob, text) && go(rest, more)

      case _ => false
    raw.startsWith("/") && !ambiguous && !segments.exists(s => s == "." || s == "..") && go(parts, segments)

  /** Whether `pattern` matches every path that `other` matches. */
  def subsumes(other: PathPattern): Boolean =
    val aParts = pattern.unwrap.split('/').toList.filter(_.nonEmpty)
    val bParts = other.unwrap.split('/').toList.filter(_.nonEmpty)
    // Replace `*` in `b` with NUL (which valid patterns never contain) so every `*` in
    // `b` must be matched by a `*` wildcard in `a`.
    def segSubsumes(a: String, b: String): Boolean =
      a.split("\\*", -1).map(java.util.regex.Pattern.quote).mkString("[^/]*").r.matches(b.replace('*', '\u0000'))
    def go(a: List[String], b: List[String]): Boolean = (a, b) match
      case (Nil, Nil) => true

      case ("**" :: rest, _) => go(rest, b) || (b.nonEmpty && go(a, b.tail))

      case (_, "**" :: _) => false

      case (ga :: ra, gb :: rb) => segSubsumes(ga, gb) && go(ra, rb)

      case _ => false
    go(aParts, bParts)
