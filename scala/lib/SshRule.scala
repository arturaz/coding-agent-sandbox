// The rules of commands on the remote hosts of `--ssh-ro-linux` and `--ssh-ro-macos`
// (`approvals.ssh` in nix/module/approvals.nix): from the Nix settings, from the
// answers "Always" of the dialog (one JSON line each in the saved file), and from the
// answers "for this session" (the same lines in the file of the session).
// agent-host-command applies them, and agent-approvals prints the saved ones as Nix.
// See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*

/** The name of a command on a remote host: not a path, not an option, not a wildcard,
  * and no character that a shell reads.
  */
object RemoteCommandName extends MatchingText("[A-Za-z0-9][A-Za-z0-9._-]{0,127}".r, Noun("a command name"))
type RemoteCommandName = RemoteCommandName.Type

/** A word of an [[SshPattern]] after the command. */
enum PatternWord:
  /** This word only. */
  case Literal(word: CliWord)

  /** Any one word: `*`. */
  case One

  /** Zero or more words, only at the end: `**`. */
  case Rest

  /** The word as a rule has it. */
  def text: String = this match
    case Literal(word) => word.unwrap

    case One => "*"

    case Rest => "**"

object PatternWord:
  def of(word: CliWord): PatternWord = word.unwrap match
    case "*" => One

    case "**" => Rest

    case _ => Literal(word)

/** The command and the arguments that a rule covers. */
final case class SshPattern(command: RemoteCommandName, args: Vector[PatternWord]):

  /** Whether the pattern covers `name` with the arguments `words`. */
  def matches(name: RemoteCommandName, words: Vector[CliWord]): Boolean =
    def rest(pattern: List[PatternWord], words: List[CliWord]): Boolean = (pattern, words) match
      case (Nil, Nil) => true

      case (PatternWord.Rest :: _, _) => true

      case (PatternWord.One :: p, _ :: w) => rest(p, w)

      case (PatternWord.Literal(l) :: p, word :: w) => l == word && rest(p, w)

      case (PatternWord.One :: _, Nil) | (PatternWord.Literal(_) :: _, Nil) | (Nil, _ :: _) => false
    name == command && rest(args.toList, words.toList)

  /** The words of the pattern, as a rule has them. */
  def words: Vector[CliWord] = CliWord(command.unwrap) +: args.map(w => CliWord(w.text))

  /** The argument words when the pattern has no wildcards (`*` or `**`). */
  def literalArgs: Option[Vector[CliWord]] =
    args.traverse {
      case PatternWord.Literal(word) => Some(word)
      case PatternWord.One | PatternWord.Rest => None
    }

  /** Whether this pattern matches every command and argument list that `other` matches. */
  def subsumes(other: SshPattern): Boolean =
    def go(a: List[PatternWord], b: List[PatternWord]): Boolean = (a, b) match
      case (Nil, Nil) => true

      case (PatternWord.Rest :: _, _) => true

      case (_, PatternWord.Rest :: _) => false

      case (PatternWord.One :: ra, _ :: rb) => go(ra, rb)

      case (PatternWord.Literal(la) :: ra, PatternWord.Literal(lb) :: rb) => la == lb && go(ra, rb)

      case _ => false
    command == other.command && go(args.toList, other.args.toList)

object SshPattern:

  /** `words` as a pattern: the command first. `**` only at the end, and no control
    * characters.
    */
  def parse(words: Vector[CliWord]): Either[Message, SshPattern] = words match
    case first +: rest =>
      val args = rest.map(PatternWord.of)
      for
        command <- RemoteCommandName.parse(first.unwrap)
        _ <- Either.cond(!args.dropRight(1).contains(PatternWord.Rest), (), msg"In a rule, ** comes only as the last word.")
        _ <- Either.cond(
          !rest.exists(_.unwrap.exists(_.isControl)),
          (),
          msg"A word of a rule has a control character (for example, a new line)."
        )
      yield SshPattern(command, args)

    case _ => Left(msg"A rule has no command.")

/** The hosts that a rule covers. */
enum SshHosts:
  /** All hosts of `--ssh-ro-linux` and `--ssh-ro-macos`: `*`. */
  case All

  case Only(host: SshDestination)

  def covers(host: SshDestination): Boolean = this match
    case All => true

    case Only(h) => h == host

  /** The hosts as a rule has them. */
  def text: String = this match
    case All => "*"

    case Only(h) => h.unwrap

object SshHosts:
  def parse(text: String): Either[Message, SshHosts] =
    if text == "*" then Right(All) else SshDestination.parse(text).map(Only(_))

  given Show[SshHosts] = Show.show(_.text)

/** A rule of the commands on remote hosts. */
final case class SshRule(answer: RuleAnswer, hosts: SshHosts, pattern: SshPattern):
  def covers(host: SshDestination, command: RemoteCommandName, args: Vector[CliWord]): Boolean =
    hosts.covers(host) && pattern.matches(command, args)

  /** One line of JSON, for a file of rules. Two rules with the same line are the same. */
  def line: String = upickle.default.write(this)

  /** Whether this rule covers every remote command that `other` covers, with an answer
    * that wins over or equals `other`'s. A deny rule wins over an allow rule.
    */
  def subsumes(other: SshRule): Boolean =
    val hostsCover = (hosts, other.hosts) match
      case (SshHosts.All, _)                         => true
      case (SshHosts.Only(a), SshHosts.Only(b))      => a == b
      case (SshHosts.Only(_), SshHosts.All)          => false
    val answerCovers = (answer, other.answer) match
      case (RuleAnswer.Deny, _)                      => true
      case (RuleAnswer.Allow, RuleAnswer.Allow)      => true
      case (RuleAnswer.Allow, RuleAnswer.Deny)       => false
    hostsCover && answerCovers && pattern.subsumes(other.pattern)

  /** Whether the built-in read-only remote commands (`remoteRules`) already allow this
    * rule without a dialog. Only a literal allow rule can be covered: wildcards could
    * match options that `ArgRule` refuses. When a command exists on both Linux and macOS,
    * both platforms must allow it because the rule does not state the host's system.
    */
  def coveredByRemote(remoteRules: RemoteRules): Boolean =
    answer match
      case RuleAnswer.Deny => false

      case RuleAnswer.Allow =>
        pattern.literalArgs.exists { literal =>
          val cmd = CommandName(pattern.command.unwrap)
          val platforms = Vector(remoteRules.linux.get(cmd), remoteRules.darwin.get(cmd)).flatten
          platforms.nonEmpty && platforms.forall(rule => ArgRule.check(cmd, rule, literal).isRight)
        }

  /** Whether Nix settings (`nixRules` or `remoteRules`) already supersede this rule. */
  def supersededBy(nixRules: Vector[SshRule], remoteRules: RemoteRules): Boolean =
    nixRules.exists(_.subsumes(this)) || coveredByRemote(remoteRules)

object SshRule:
  /** A rule in JSON: `{"answer":"Allow","host":"*","pattern":["df","-h"]}`. */
  private final case class WireRule(answer: RuleAnswer, host: String, pattern: Vector[String])
      derives upickle.default.ReadWriter

  private def fromWire(wire: WireRule): Either[Message, SshRule] =
    (SshHosts.parse(wire.host), SshPattern.parse(wire.pattern.map(CliWord(_)))).mapN(SshRule(wire.answer, _, _))

  given upickle.default.ReadWriter[SshRule] = upickle.default.readwriter[WireRule].bimap(
    rule => WireRule(rule.answer, rule.hosts.text, rule.pattern.words.map(_.unwrap)),
    wire => fromWire(wire).fold(why => throw IllegalArgumentException(why.unwrap), identity)
  )

  /** One line of a file of rules. None for an empty line or a `#` line. */
  def parseLine(line: String): Option[Either[Message, SshRule]] =
    val trimmed = line.trim
    if trimmed.isEmpty || trimmed.startsWith("#") then None
    else
      Some(
        scala.util
          .Try(upickle.default.read[WireRule](trimmed))
          .toEither
          .leftMap(e => msg"Not an ssh rule ($trimmed): ${String.valueOf(e.getMessage)}.")
          .flatMap(fromWire)
      )

  /** The lines of a file of rules. */
  def parseAll(text: String): Vector[Either[Message, SshRule]] = text.linesIterator.toVector.flatMap(parseLine)

  /** The rules in `file`, without the lines that are not rules. Nothing when there is
    * no file.
    */
  def readFile(file: os.Path): IO[Vector[SshRule]] =
    Files.readIfExists(file).map(_.toVector.flatMap(parseAll).collect { case Right(rule) => rule })

  /** Adds `rule` at the end of `file` (mode 0600). */
  def save(file: os.Path, rule: SshRule): IO[Unit] = Files.appendPrivate(file, show"${rule.line}\n")

  /** What `rules` decide for `command` with `args` on `host`. A deny rule wins. None:
    * no rule covers it.
    */
  def decide(rules: Vector[SshRule], host: SshDestination, command: RemoteCommandName, args: Vector[CliWord]): Option[RuleAnswer] =
    val answers = rules.filter(_.covers(host, command, args)).map(_.answer)
    if answers.contains(RuleAnswer.Deny) then Some(RuleAnswer.Deny) else answers.headOption

  /** The text that the editor of "Always allow" starts with: the host, the command
    * and its arguments, quoted when they need it.
    */
  def editorText(host: SshDestination, command: RemoteCommandName, args: Vector[CliWord]): CommandLine =
    CommandLine.of(host.unwrap +: command.unwrap +: args.map(_.unwrap))

  /** The allow rule of the editor's `text`: the host (or `*`), the command and its
    * arguments. Fails when it does not cover `command` with `args` on `host`: the user
    * would then allow another command than the agent's.
    */
  def fromEditor(
      text: CommandLine,
      host: SshDestination,
      command: RemoteCommandName,
      args: Vector[CliWord]
  ): Either[Message, SshRule] =
    for
      words <- text.words
      rule <- words match
        case h +: rest if rest.nonEmpty =>
          (SshHosts.parse(h.unwrap), SshPattern.parse(rest)).mapN(SshRule(RuleAnswer.Allow, _, _))

        case _ => Left(msg"Give the host (or *), then the command and its arguments.")
      _ <- Either.cond(
        rule.covers(host, command, args),
        (),
        msg"The rule `${text.unwrap}` does not cover the agent's command. Thus it is not saved."
      )
    yield rule
