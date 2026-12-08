// The rules of the approval dialog: which requests to a domain that is not listed
// get through without a question, and which fail. The same rules come from the Nix
// settings (`approvals.rules`) and from a file that the dialog's answers "always"
// write (`approvals.saved`), one file for each agent and profile.
package agentsandbox.lib

/** A host and its port: `example.com:443`. */
object Destination extends TextNewtype:
  extension (to: Type)
    /** The host part before `:port`. */
    def host: ProxyDomain = ProxyDomain(to.unwrap.takeWhile(_ != ':'))
type Destination = Destination.Type

/** A title of the approval dialog. */
object DialogTitle extends TextNewtype
type DialogTitle = DialogTitle.Type

/** The text of the approval dialog, under its title. */
object DialogBody extends TextNewtype
type DialogBody = DialogBody.Type

/** What the approval dialog shows. */
final case class DialogText(title: DialogTitle, body: DialogBody)

/** What a rule does with the requests that it covers. */
enum RuleAnswer derives upickle.default.ReadWriter:
  case Allow

  case Deny

object RuleAnswer:
  /** The word of a line in the file of rules. */
  extension (answer: RuleAnswer)
    def word: String = answer match
      case Allow => "allow"

      case Deny => "deny"

  def ofWord(word: String): Option[RuleAnswer] = values.find(_.word == word)

/** One rule of the approval dialog. A deny rule wins over an allow rule.
  *
  * @param method
  *   The method of the HTTPS requests that it covers. None: all methods, and the
  *   connections to the destination that nono does not decrypt.
  * @param paths
  *   The paths of the requests that it covers. `PathPattern.all` when `method` is None.
  */
final case class ApprovalRule(answer: RuleAnswer, to: Destination, method: Option[HttpMethodName], paths: PathPattern)
    derives upickle.default.Reader:

  /** Whether the rule covers all paths of its method. */
  def allPaths: Boolean = paths.unwrap == PathPattern.all.unwrap

  /** The rule as a line of the file: `allow example.com:443 GET /v1`, without the
    * paths when it covers all of them.
    */
  def line: String =
    (Vector(answer.word, to.unwrap) ++ method.map(_.unwrap) ++ Option.unless(allPaths)(paths.unwrap)).mkString(" ")

  /** Whether this rule covers every request that `other` covers, with an answer that
    * wins over or equals `other`'s. A deny rule wins over an allow rule.
    */
  def subsumes(other: ApprovalRule): Boolean =
    val answerCovers = (answer, other.answer) match
      case (RuleAnswer.Deny, _)                     => true
      case (RuleAnswer.Allow, RuleAnswer.Allow)     => true
      case (RuleAnswer.Allow, RuleAnswer.Deny)      => false
    val methodCovers = method match
      case None    => true
      case Some(m) => other.method.contains(m)
    answerCovers && to == other.to && methodCovers && paths.subsumes(other.paths)

  /** Whether nono's proxy domain allowlist (`domains`) already allows every request that
    * this rule covers. nono calls the approval dialog only when `domains` does not allow
    * the request, so any rule covered by `domains` has no effect.
    */
  def coveredByDomains(domains: Vector[DomainAccess]): Boolean =
    method.exists(m =>
      domains.exists(d =>
        d.domain == to.host && d.endpoints.exists(e => e.method == m && e.path.subsumes(paths))
      )
    )

  /** Whether Nix settings (`nixRules` or `domains`) already supersede this rule. */
  def supersededBy(nixRules: Vector[ApprovalRule], domains: Vector[DomainAccess]): Boolean =
    nixRules.exists(_.subsumes(this)) || coveredByDomains(domains)

object ApprovalRule:

  /** The rule in a line of the file: `<allow|deny> <host>:<port> [<METHOD> [<paths>]]`.
    * None: an empty line, or a comment (`#`). Left: a line that is not a rule, and why.
    */
  def parse(line: String): Option[Either[Message, ApprovalRule]] =
    val words = line.trim.split(" +").toVector.filter(_.nonEmpty)
    def rule(word: String, to: String, method: Option[String], paths: Option[String]): Either[Message, ApprovalRule] =
      for
        answer <- RuleAnswer.ofWord(word).toRight(msg"A rule starts with allow or deny, not $word.")
        _ <- Either.cond(to.matches("[A-Za-z0-9.-]+:[0-9]+"), (), msg"$to is not <host>:<port>.")
        _ <- Either.cond(method.forall(_.matches("[A-Z]+")), (), msg"${method.getOrElse("")} is not an HTTP method.")
        pattern <- paths.fold(Right(PathPattern.all))(PathPattern.parse)
      yield ApprovalRule(answer, Destination(to), method.map(HttpMethodName(_)), pattern)
    words match
      case Vector() => None

      case first +: _ if first.startsWith("#") => None

      case Vector(word, to) => Some(rule(word, to, None, None))

      case Vector(word, to, method) => Some(rule(word, to, Some(method), None))

      case Vector(word, to, method, paths) => Some(rule(word, to, Some(method), Some(paths)))

      case _ => Some(Left(msg"A rule has two to four words: $line."))

  /** The rules in the text of a file, and the lines that are not rules. */
  def parseAll(text: String): Vector[Either[Message, ApprovalRule]] =
    text.linesIterator.toVector.flatMap(parse)
