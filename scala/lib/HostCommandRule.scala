// Argument rules for host and remote read-only commands (`argOptions` and
// `remoteSystemCommands` in nix/module/host-commands.nix). agent-host-command checks
// requests against them, and agent-approvals checks whether a saved ssh rule is already
// allowed by them.
package agentsandbox.lib

import cats.syntax.all.*

/** How the program reads the agent's arguments after the verb. */
enum AfterVerb:
  /** As they are: an argument with a dash is an option. */
  case AsGiven

  /** After `--`: as arguments, not as options. ssh reads options also after the host,
    * and `-o ProxyCommand=...` would run a command outside the sandbox.
    */
  case EndOfOptions

object AfterVerb:
  /** The rule's `endOfOptions` (host-commands.nix): true for [[EndOfOptions]]. */
  given upickle.default.Reader[AfterVerb] =
    upickle.default.reader[Boolean].map(ended => if ended then EndOfOptions else AsGiven)

/** What a command of the list can do with its arguments (`argOptions` in
  * host-commands.nix).
  *
  * @param fixedArgs
  *   the arguments before the agent's (`--no-pager`).
  * @param verbs
  *   when set, the agent's first argument must be one of these (systemctl's `status`).
  *   None: any first argument, or none.
  * @param options
  *   the options without a value that the agent can give, by their exact form (`--user`,
  *   `-a`, `-br`). No getopt prefix abbreviations.
  * @param valueOptions
  *   the options with a value that the agent can give (`--output`, `-o`), by their exact
  *   form. With `=value` or an attached short-option value (`-n50`), the value stays in
  *   the same word. Otherwise, the next word is the value only when it does not start
  *   with `-`.
  * @param positional
  *   whether the agent can give arguments that are not options (and not their values,
  *   and not the verb). ps reads such words as BSD options, and its `e` shows the
  *   environment of the processes. macOS's `log show` reads such a word as the path of
  *   a log archive.
  * @param endOfOptions
  *   how the program reads the agent's arguments after the verb.
  * @param allowOptionsOnly
  *   when `verbs` is set, also allow calls with no verb when every argument is an
  *   allowed option (no positional arguments, e.g. `systemctl --failed`).
  */
final case class ArgRule(
    fixedArgs: Vector[CliWord],
    verbs: Option[Vector[CliWord]],
    options: Vector[CliWord],
    valueOptions: Vector[CliWord],
    positional: Boolean,
    endOfOptions: AfterVerb,
    allowOptionsOnly: Boolean = false
) derives upickle.default.Reader:

  /** The arguments of the program after `fixedArgs`: the agent's `args`, with `--`
    * after the verb (before all of them, without `verbs`) for [[AfterVerb.EndOfOptions]].
    */
  def programArgs(args: Vector[CliWord]): Vector[CliWord] = endOfOptions match
    case AfterVerb.AsGiven => args

    case AfterVerb.EndOfOptions =>
      val hasVerb = verbs.exists(vs => args.headOption.exists(vs.contains))
      val (verb, rest) = args.splitAt(if hasVerb then 1 else 0)
      verb ++ Vector(CliWord("--")) ++ rest

object ArgRule:
  /** Whether an allowed option consumes the next word as its value. */
  private enum ValueMode:
    case NoValue, NextArg

  /** Whether a short-option group (`-al`, `-n50`, `-eo`) uses only allowed options.
    * Returns `Some(ValueMode.NextArg)` when the last option takes the next word as its
    * value, `Some(ValueMode.NoValue)` when it does not (or the value is attached), and
    * `None` when a letter is not allowed.
    */
  private def checkShortGroup(rule: ArgRule, chars: List[Char]): Option[ValueMode] = chars match
    case Nil => Some(ValueMode.NoValue)

    case c :: rest =>
      val flag = CliWord(show"-$c")
      if rule.options.contains(flag) then checkShortGroup(rule, rest)
      else if rule.valueOptions.contains(flag) then Some(if rest.isEmpty then ValueMode.NextArg else ValueMode.NoValue)
      else None

  /** Checks `args` after the verb against `rule`'s option allowlist and `positional`. */
  private def checkArgs(name: CommandName, rule: ArgRule, args: List[CliWord], mode: AfterVerb): Either[Message, Unit] =
    args match
      case Nil => Right(())

      case word :: rest =>
        val w = word.unwrap
        if mode == AfterVerb.EndOfOptions then
          if !rule.positional then Left(msg"$name: in the sandbox, $word is not allowed: give only options (with a dash).")
          else Right(())
        else if w == "--" then checkArgs(name, rule, rest, AfterVerb.EndOfOptions)
        else if w.startsWith("-") && w != "-" then
          val optName = w.takeWhile(_ != '=')
          val hasEquals = w.contains('=')
          val valueMode: Option[ValueMode] =
            if !hasEquals && rule.options.contains(word) then Some(ValueMode.NoValue)
            else if rule.valueOptions.contains(CliWord(optName)) then
              Some(if hasEquals then ValueMode.NoValue else ValueMode.NextArg)
            else if !w.startsWith("--") && !hasEquals then checkShortGroup(rule, w.drop(1).toList)
            else None
          valueMode match
            case None => Left(msg"$name: the option $word is not allowed in the sandbox.")

            case Some(takes) =>
              // Never skip a word that starts with `-`: an option with an optional
              // argument (such as `journalctl -b`) does not consume it, so the program
              // would read that word as an option.
              val nextRest =
                if takes == ValueMode.NextArg && rest.headOption.exists(next => !next.unwrap.startsWith("-")) then rest.drop(1)
                else rest
              checkArgs(name, rule, nextRest, AfterVerb.AsGiven)
        else if !rule.positional then Left(msg"$name: in the sandbox, $word is not allowed: give only options (with a dash).")
        else checkArgs(name, rule, rest, AfterVerb.AsGiven)

  /** Whether `rule` allows `args`. */
  def check(name: CommandName, rule: ArgRule, args: Vector[CliWord]): Either[Message, Unit] =
    val verbOk = rule.verbs.forall(verbs => args.headOption.exists(verbs.contains))
    if verbOk then
      val rest = args.toList.drop(if rule.verbs.isDefined then 1 else 0)
      checkArgs(name, rule, rest, rule.endOfOptions)
    else if rule.allowOptionsOnly && checkArgs(name, rule.copy(positional = false), args.toList, AfterVerb.AsGiven).isRight then
      Right(())
    else
      val verbs = rule.verbs.toVector.flatten.map(_.unwrap).mkString(", ")
      Left(msg"$name: in the sandbox, its first argument must be one of: $verbs.")

/** The commands of a list, by the name that the agent types. */
given namedCommandReader[A](using upickle.default.Reader[A]): upickle.default.Reader[Map[CommandName, A]] =
  upickle.default.reader[Map[String, A]].map(_.map((name, value) => CommandName(name) -> value))

/** The read-only commands of each system of a remote host (`remoteSystemCommands` in
  * host-commands.nix). The host finds the program on its own PATH.
  */
final case class RemoteRules(linux: Map[CommandName, ArgRule], darwin: Map[CommandName, ArgRule])
    derives upickle.default.Reader:
  def of(platform: RemotePlatform): Map[CommandName, ArgRule] = platform match
    case RemotePlatform.Linux => linux

    case RemotePlatform.Macos => darwin
