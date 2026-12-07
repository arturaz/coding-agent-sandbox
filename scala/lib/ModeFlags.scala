// The flags of the modes of an agent (`--nix`, `--open`, ...: `modeFlags` in
// nix/module/modes.nix), and the parts of the settings of a mode
// (nix/lib/parts.nix): how a command finds the variant of a mode with some flags, and
// the settings of that variant. agent-mode, agent-shell, agent-summarize and
// agent-sandbox use them.
package agentsandbox.lib

import cats.effect.IO
import cats.syntax.all.*
import com.monovore.decline.Opts

/** A flag of `<agent>-mode`, without `--`: `nix`, `read-only`. */
object FlagName extends TextNewtype:
  extension (name: FlagName)
    /** The flag as the user types it: `--nix`. */
    def word: CliWord = CliWord(show"--$name")
type FlagName = FlagName.Type

/** An option of a mode that a flag sets (modes.nix): `network`. */
object ModeOption extends TextNewtype
type ModeOption = ModeOption.Type

/** A value of an option, as the key of its part (`valueKey` in modes.nix): `api`,
  * `true`.
  */
object OptionValue extends TextNewtype
type OptionValue = OptionValue.Type

/** The name of a variant of a mode: the mode, and `+<flag>` for each flag that it adds,
  * in the order of the names (`sandbox+nix+open`). `AGENT_SANDBOX_MODE` has it.
  */
object VariantName extends TextNewtype:
  extension (name: VariantName)
    /** The mode and the flags that the name has. */
    def words: VariantWords =
      name.unwrap.split('+').toVector match
        case mode +: flags => VariantWords(ModeName(mode), flags.map(FlagName(_)))
        case _             => VariantWords(ModeName(name.unwrap), Vector.empty)
type VariantName = VariantName.Type

/** A mode and flags, as the name of a variant has them ([[VariantName.words]]). */
final case class VariantWords(mode: ModeName, flags: Vector[FlagName])

/** Why a mode does not take a flag or a pair of flags (a rule of modes.nix). It ends
  * with a period.
  */
object RefusalReason extends TextNewtype
type RefusalReason = RefusalReason.Type

/** A flag and its help (`help` of `modeFlags` in modes.nix).
  *
  * @param gives
  *   What the flag gives the mode.
  * @param note
  *   What the agent can do with it.
  */
final case class FlagHelp(name: FlagName, gives: Help, note: Help) derives upickle.default.Reader:
  /** The flag's help, in one line. */
  def help: Help = Help(show"Give $gives $note")

object FlagHelp:
  /** The flags as options of a command, in the order of `flags`. */
  def opts(flags: Vector[FlagHelp]): Opts[Vector[FlagName]] =
    flags
      .traverse(f => Opts.flag(f.name.unwrap, f.help.unwrap).orFalse.map(on => Option.when(on)(f.name)))
      .map(_.flatten)

/** Whether a mode takes a flag. */
enum FlagStatus derives upickle.default.Reader:
  /** The mode has what the flag gives already: the flag adds nothing. */
  case Has

  /** The flag sets an option of the mode. */
  case Takes

  /** A rule of modes.nix does not allow the mode with the flag. */
  case Refused(reason: RefusalReason)

/** A flag of a mode: the option that it sets, to which value, and whether the mode
  * takes it.
  */
final case class ModeFlag(name: FlagName, option: ModeOption, value: OptionValue, status: FlagStatus)
    derives upickle.default.Reader:

  /** Whether the flag sets an option of the mode. */
  def takes: Boolean = status match
    case FlagStatus.Takes                       => true
    case FlagStatus.Has | FlagStatus.Refused(_) => false

/** Two flags that a mode takes, but not together.
  *
  * @param flags
  *   The two flags.
  */
final case class FlagPair(flags: Vector[FlagName], reason: RefusalReason) derives upickle.default.Reader

/** The value of an option of a mode. */
final case class OptionSetting(option: ModeOption, value: OptionValue) derives upickle.default.Reader

/** A mode with the flags that it adds: its options have their values.
  *
  * @param added
  *   The flags that set an option of the mode, in the order of their names. Empty:
  *   the mode itself.
  * @param values
  *   The value of each option that a flag sets.
  */
final case class ModeVariant(mode: ModeName, added: Vector[FlagName], values: Vector[OptionSetting]):
  def name: VariantName = VariantName((mode.unwrap +: added.map(_.unwrap)).mkString("+"))

  /** The added flags as the user types them: `--nix --system`. */
  def words: Vector[CliWord] = added.map(_.word)

  /** The name of the variant's command: `base`, the command of the mode, without
    * flags. With flags, `<agent>-<variant>`, with `_` in place of `+`
    * (`claude-sandbox_nix`): nono's audit has it as the name of the session.
    *
    * @param agent
    *   The command of the agent (`claude`, `agent-shell-claude`).
    */
  def command(base: CommandName, agent: CommandName): CommandName =
    if added.isEmpty then base else CommandName(show"$agent-${name.unwrap.replace('+', '_')}")

/** What a command needs to know of the flags of a mode (`json` of `modeFlags` in
  * modes.nix).
  *
  * @param values
  *   The mode's value of each option that a flag sets.
  * @param pairs
  *   The pairs of flags that the mode takes, but not together. Each rule of modes.nix
  *   has two options, thus a set of flags breaks a rule only when one flag or one pair
  *   of them does.
  */
final case class ModeFlags(mode: ModeName, values: Vector[OptionSetting], flags: Vector[ModeFlag], pairs: Vector[FlagPair])
    derives upickle.default.Reader:

  /** The mode with the flags `wanted`, or why the mode does not take them. */
  def variant(wanted: Vector[FlagName]): Either[Message, ModeVariant] =
    val asked = wanted.distinct
    for
      known <- asked.traverse(name =>
        flags.find(_.name == name).toRight(msg"${name.word} is not a flag (${flags.map(_.name.word).mkString(", ")}).")
      )
      _ <- known.traverse_(f =>
        f.status match
          case FlagStatus.Refused(reason)        => Left(msg"The mode $mode does not take ${f.name.word}: $reason")
          case FlagStatus.Has | FlagStatus.Takes => Right(())
      )
      added = flags.filter(f => f.takes && asked.contains(f.name))
      names = added.map(_.name)
      _ <- pairs
        .find(_.flags.forall(names.contains))
        .toLeft(())
        .leftMap(p => msg"The mode $mode does not take ${p.flags.map(_.word).mkString(" ")}: ${p.reason}")
    yield ModeVariant(
      mode,
      names,
      values.map(v => added.find(_.option == v.option).fold(v)(f => OptionSetting(f.option, f.value)))
    )

  /** The mode without flags. */
  def base: ModeVariant = ModeVariant(mode, Vector.empty, values)

/** A part of the settings of a mode: what the value `value` of the option `option`
  * adds to the base (nix/lib/parts.nix).
  */
final case class OptionPart(option: ModeOption, value: OptionValue, settings: ujson.Value)
    derives upickle.default.Reader

/** The settings of a mode, as a base and the parts of the values of its options
  * (`split` in nix/lib/parts.nix).
  *
  * @param parts
  *   A part for each value of each option that the mode or a flag that it takes gives.
  *   Empty: the settings do not depend on flags.
  */
final case class SettingsParts(base: ujson.Value, parts: Vector[OptionPart]) derives upickle.default.Reader:

  /** The settings with the values `values` of the options: the base merged with the part
    * of each value.
    */
  def settingsOf(values: Vector[OptionSetting]): Either[Message, ujson.Value] =
    values.foldLeftM(base)((settings, v) =>
      parts
        .find(p => p.option == v.option && p.value == v.value)
        .toRight(msg"The settings have no part for ${v.option} = ${v.value}.")
        .flatMap(p => Json.merge(settings, p.settings, JsonPath("")))
    )

  /** The settings of `variant`, as an `A`. */
  def decode[A: upickle.default.Reader](variant: ModeVariant): Either[Message, A] =
    settingsOf(variant.values).flatMap(json =>
      Either
        .catchNonFatal(upickle.default.read[A](json))
        .leftMap(e => msg"The settings of ${variant.name} are not right: ${e.getMessage}.")
    )

object ModeFlagsEnv:

  /** The flags that agent-mode gives the command of a mode, as a JSON list of their
    * names. The command unsets it ([[take]]), thus the agent does not get it.
    */
  val variable: EnvVar = EnvVar("AGENT_SANDBOX_FLAGS")

  /** The environment that gives the command of a mode the flags `names`. Without flags,
    * none: then a command that does not read the variable (agent-unsandboxed) does not
    * give it to the agent either.
    */
  def env(names: Vector[FlagName]): Env =
    if names.isEmpty then Env.empty else Env(Map(variable.unwrap -> upickle.default.write(names.map(_.unwrap))))

  /** The flags of [[variable]], which this unsets. None: no flags. */
  def take: ScriptT[Vector[FlagName]] =
    Env.take(variable).liftToScript.flatMap {
      case None       => Vector.empty[FlagName].pure[ScriptT]
      case Some(text) => Json.decode[Vector[String]](text, Noun(variable.unwrap), Noun("a list of flags")).map(_.map(FlagName(_)))
    }
