// The text that tells an agent in the sandbox what its mode and flags give it, and how
// the agent gets the text at each start (`sessionInstructions` of an agent in
// nix/module/default.nix): a flag of its system prompt, a key of its configuration, or
// a file in a directory that a flag adds to its workspace. The text is for one session:
// two sessions in different modes do not share it. agent-sandbox uses it. See
// docs/agent-sandbox.md.
package agentsandbox.lib

import cats.effect.{IO, Resource}
import cats.syntax.all.*

/** The text for the agent, in Markdown. */
object InstructionsText extends TextNewtype
type InstructionsText = InstructionsText.Type

/** A key of an agent's configuration: `developer_instructions`. */
object ConfigKeyName extends TextNewtype
type ConfigKeyName = ConfigKeyName.Type

/** How an agent gets the text (`sessionInstructions` in nix/module/default.nix). */
enum InstructionsWay derives upickle.default.Reader:
  /** A flag that adds its value to the system prompt (`--append-system-prompt`). */
  case Flag(flag: CliWord)

  /** A flag that sets `key` of the configuration for this session (`-c`), with the
    * text as a TOML string.
    */
  case ConfigKey(flag: CliWord, key: ConfigKeyName)

  /** A flag that adds a directory to the workspace (`--add-dir`). The agent reads
    * `file` in that directory as its instructions.
    */
  case AddDir(flag: CliWord, file: os.RelPath)

/** What agent-sandbox needs for the text (`instructions` in nix/module/sandbox.nix).
  *
  * @param modeCommand
  *   The command that starts the agent in a mode with flags (`claude-mode`).
  */
final case class SessionInstructions(way: InstructionsWay, access: SandboxAccess, modeCommand: CommandName)
    derives upickle.default.Reader

/** A directory of one session in the agents' home.
  *
  * @param host
  *   Its path outside the sandbox.
  * @param inside
  *   Its path in the sandbox.
  */
final case class SessionDir(host: os.Path, inside: os.Path)

object SessionInstructions:

  /** The text with what the sandbox of `instructions` gives the agent in the mode and
    * flags of `variant`, with what the session adds (`adds`): the lists of
    * `<agent>-mode --details`.
    */
  def text(instructions: SessionInstructions, variant: ModeVariant, adds: SessionAdds): InstructionsText =
    val command = (Vector(instructions.modeCommand.unwrap, variant.mode.unwrap) ++ variant.words.map(_.unwrap)).mkString(" ")
    val sections = instructions.access.sections(Vector.empty, adds)
    val lines = Vector(
      "# The sandbox of this session",
      "",
      show"You run in agent-sandbox, started with `$command`. These lists come from `${instructions.modeCommand} --details`. " +
        "In them, \"you\" is the user."
    ) ++ sections.flatMap(s => Vector("", show"## ${s.title}", "") ++ s.entries.map(e => show"- $e"))
    InstructionsText(lines.mkString("", "\n", "\n"))

  /** The words before the agent's own arguments that give it `text`. `dir` is the
    * directory of the session for [[InstructionsWay.AddDir]], with the file in it.
    * None: the agent does not get the text.
    */
  def words(way: InstructionsWay, text: InstructionsText, dir: Option[SessionDir]): Vector[CliWord] = way match
    case InstructionsWay.Flag(flag) => Vector(flag, CliWord(text.unwrap))

    // A JSON string is also a TOML string: TOML has the same escapes.
    case InstructionsWay.ConfigKey(flag, key) =>
      Vector(flag, CliWord(show"$key=${ujson.Str(text.unwrap).render()}"))

    case InstructionsWay.AddDir(flag, _) => dir.toVector.flatMap(d => Vector(flag, CliWord(d.inside.toString)))

  /** On macOS, the directory with the directories of the sessions, in the agents' home. */
  val homeDirs: os.RelPath = os.rel / ".cache" / "agent-sandbox" / "instructions"

  /** For [[InstructionsWay.AddDir]]: a directory of the session at `root/dirs/<pid>`,
    * with `text` in `file`. It goes away when the session stops. `inside` gives its
    * path in the sandbox from its path outside. None for the other ways, and when the
    * directory cannot be made.
    *
    * @param root
    *   A directory that exists. `dirs` in it can be in the reach of the agent, but not
    *   `root` itself.
    */
  def dir(
      way: InstructionsWay,
      text: InstructionsText,
      root: os.Path,
      dirs: os.RelPath,
      pid: Pid,
      inside: os.Path => os.Path
  ): Resource[IO, Option[SessionDir]] =
    way match
      case InstructionsWay.Flag(_) | InstructionsWay.ConfigKey(_, _) => Resource.pure(None)

      case InstructionsWay.AddDir(_, file) =>
        val host = root / dirs / show"$pid"
        val made = SessionDir(host, inside(host))
        // The agent can change its home: a link in place of a directory could send the
        // writes and the removal to another place. Thus the real path must be the
        // expected one.
        def parentIsReal: Boolean =
          os.Path((host / os.up).toNIO.toRealPath()) == os.Path(root.toNIO.toRealPath()) / dirs
        val make = IO.blocking {
          scala.util.Try {
            os.makeDir.all(made.host / os.up, perms = "rwx------")
            Option.when(parentIsReal) {
              os.remove.all(made.host)
              os.makeDir(made.host, perms = "rwx------")
              os.write(made.host / file, text.unwrap, perms = "rw-------")
              made
            }
          }.toOption.flatten
        }
        // A session that replaced itself with the sandbox (`Proc.exec`) cannot remove
        // its directory. The next start removes the directories of the processes that
        // stopped.
        val removeStopped = IO
          .blocking(
            scala.util
              .Try(if parentIsReal then os.list(made.host / os.up).toVector else Vector.empty[os.Path])
              .getOrElse(Vector.empty[os.Path])
          )
          .flatMap(_.traverse_(entry =>
            entry.last.toIntOption.traverse_(n =>
              Proc.isAlive(Pid(n)).flatMap(alive => IO.blocking(scala.util.Try(os.remove.all(entry)): Unit).unlessA(alive))
            )
          ))
        Resource.make(make.flatTap(_ => removeStopped))(
          _.traverse_(d => IO.blocking(scala.util.Try(if parentIsReal then os.remove.all(d.host)): Unit))
        )
