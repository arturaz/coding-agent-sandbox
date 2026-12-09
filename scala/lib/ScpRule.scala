// The rules of the copies with scp to and from the remote hosts (`approvals.scp` in
// nix/module/approvals.nix): from the Nix settings, from the answers "Always" of the
// dialog (one JSON line each in the saved file), and from the answers "for this
// session" (the same lines in the file of the session). agent-host-command applies
// them. See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.syntax.all.*
import cats.effect.IO

/** The paths that a rule of scp covers: `~`, `~/<path>` (on the remote host) or
  * `/<path>`. In a part, `*` is any text. `**` (a whole part) is zero or more parts. No
  * `.` or `..` part, no empty part, no control character, and no other character of a
  * glob (`?[]\`).
  */
object FilePattern
    extends CheckedText(text =>
      val parts = FilePattern.partsOf(text)
      val start = text == "~" || text == "/" || text.startsWith("~/") || text.startsWith("/")
      if !start then Some("A path of a rule starts with /, ~/ or is ~.")
      else if text.exists(c => c.isControl || "?[]\\".contains(c)) then
        Some("A path of a rule has no control character, and only * and ** as wildcards.")
      else if text != "/" && parts.drop(1).exists(p => p.isEmpty || p == "." || p == "..") then
        Some("A path of a rule has no empty, . or .. part.")
      else if parts.exists(p => p.contains("**") && p != "**") then Some("** is a whole part of a path: /a/**/b, not /a**.")
      else None
    ):

  /** The parts of `path`: the first is `~` (the home on the host) or empty (`/`). */
  def partsOf(path: String): List[String] =
    if path == "/" then List("") else path.split("/", -1).toList

  /** The pattern that covers only `path`. None when a part is `*` or `**`: the
    * pattern would cover more.
    */
  def exactly(path: String): Option[FilePattern] =
    Option.unless(path.contains('*'))(parse(path).toOption).flatten

  extension (pattern: FilePattern)
    def matches(path: String): Boolean = SegmentGlob.matches(partsOf(pattern.unwrap), partsOf(path))

    /** Whether `pattern` matches every path that `other` matches. */
    def subsumes(other: FilePattern): Boolean = SegmentGlob.subsumes(partsOf(pattern.unwrap), partsOf(other.unwrap))
type FilePattern = FilePattern.Type

/** A rule of the copies with scp.
  *
  * @param recursion
  *   `Recursive`: the rule covers copies with `-r` and without. `Single`: only copies
  *   without `-r`.
  * @param local
  *   The paths in the sandbox.
  * @param remote
  *   The paths on the host.
  */
final case class ScpRule(
    answer: RuleAnswer,
    hosts: SshHosts,
    direction: ScpDirection,
    recursion: ScpRecursion,
    local: FilePattern,
    remote: FilePattern
):
  def covers(request: ScpRequest): Boolean =
    val sameDirection = (direction, request.direction) match
      case (ScpDirection.Upload, ScpDirection.Upload) | (ScpDirection.Download, ScpDirection.Download) => true

      case (ScpDirection.Upload, ScpDirection.Download) | (ScpDirection.Download, ScpDirection.Upload) => false
    val recursionCovers = (recursion, request.recursion) match
      case (ScpRecursion.Recursive, _) | (ScpRecursion.Single, ScpRecursion.Single) => true

      case (ScpRecursion.Single, ScpRecursion.Recursive) => false
    hosts.covers(request.host) && sameDirection && recursionCovers &&
      local.matches(request.local.toString) && remote.matches(request.remote.unwrap)

object ScpRule:
  /** A rule in JSON:
    * `{"answer":"Allow","host":"*","direction":"upload","recursive":false,"local":"/a/b","remote":"~/in"}`.
    */
  private final case class WireRule(
      answer: RuleAnswer,
      host: String,
      direction: String,
      recursive: Boolean,
      local: String,
      remote: String
  ) derives upickle.default.ReadWriter

  private def fromWire(wire: WireRule): Either[Message, ScpRule] =
    (
      SshHosts.parse(wire.host),
      ScpDirection.ofWord(wire.direction).toRight(msg"${wire.direction} is not upload or download."),
      FilePattern.parse(wire.local),
      FilePattern.parse(wire.remote)
    ).mapN((hosts, direction, local, remote) =>
      ScpRule(wire.answer, hosts, direction, ScpRecursion.of(wire.recursive), local, remote)
    )

  private def toWire(rule: ScpRule): WireRule =
    WireRule(rule.answer, rule.hosts.text, rule.direction.show, rule.recursion.isRecursive, rule.local.unwrap, rule.remote.unwrap)

  given upickle.default.ReadWriter[ScpRule] = upickle.default.readwriter[WireRule].bimap(
    toWire,
    wire => fromWire(wire).fold(why => throw IllegalArgumentException(why.unwrap), identity)
  )

  private val what: Noun = Noun("an scp rule")

  /** The rules in `file`, without the lines that are not rules. */
  def readFile(file: os.Path): IO[Vector[ScpRule]] = RuleLines.readFile[ScpRule](file, what)

  /** The lines of a file of rules. */
  def parseAll(text: String): Vector[Either[Message, ScpRule]] = RuleLines.parseAll[ScpRule](text, what)

  /** What `rules` decide for `request`. A deny rule wins. None: no rule covers it. */
  def decide(rules: Vector[ScpRule], request: ScpRequest): Option[RuleAnswer] =
    RuleLines.decide(rules.filter(_.covers(request)).map(_.answer))

  /** The rule that covers only `request`. None when a path has a `*`: the rule would
    * cover more.
    */
  def exact(answer: RuleAnswer, request: ScpRequest): Option[ScpRule] =
    (FilePattern.exactly(request.local.toString), FilePattern.exactly(request.remote.unwrap)).mapN(
      ScpRule(answer, SshHosts.Only(request.host), request.direction, request.recursion, _, _)
    )

  /** The text that the editor of "Always allow" starts with: the copy itself, or with
    * `*` as a path when a path has a `*`.
    */
  def editorText(request: ScpRequest): CommandLine =
    val r = if request.recursion.isRecursive then Vector("-r") else Vector.empty
    val words = Vector(request.host.unwrap, request.direction.show) ++ r ++ Vector(request.local.toString, request.remote.unwrap)
    CommandLine.of(words.map(w => w: os.Shellable)*)

  /** The allow rule of the editor's `text`. Fails when it does not cover `request`: the
    * user would then allow another copy than the agent's.
    */
  def fromEditor(text: CommandLine, request: ScpRequest): Either[Message, ScpRule] =
    def rule(host: CliWord, direction: CliWord, recursion: ScpRecursion, local: CliWord, remote: CliWord) =
      fromWire(
        WireRule(
          RuleAnswer.Allow,
          host.unwrap,
          direction.unwrap,
          recursion.isRecursive,
          local.unwrap,
          remote.unwrap
        )
      )
    for
      words <- text.words
      parsed <- words match
        case Vector(h, d, r, l, p) if r.unwrap == "-r" => rule(h, d, ScpRecursion.Recursive, l, p)

        case Vector(h, d, l, p) => rule(h, d, ScpRecursion.Single, l, p)

        case _ => Left(msg"Give the host (or *), upload or download, -r for a directory, the local path and the remote path.")
      _ <- Either.cond(
        parsed.covers(request),
        (),
        msg"The rule `${text.unwrap}` does not cover the agent's copy. Thus it is not saved."
      )
    yield parsed
