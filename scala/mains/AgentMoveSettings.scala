// agent-move-settings (nix/module/sandbox.nix: claude-move-settings, codex-move-settings,
// agy-move-settings): moves the settings, logins, history and memory of a coding agent
// (`paths`) from the user's home into the home of its sandbox (`sandboxHome`). Then the
// agent in the sandbox has them, and no copy stays in the user's home. The paths in
// `keep` stay in the user's home. When a directory is in both homes, the command moves
// its contents one by one. When something else is in both homes, it moves nothing.
// With --replace, it replaces the copy in the sandbox's home with the user's copy.
// Stop all sessions of the agent before you run it. See docs/agent-sandbox.md.
package agentsandbox.move_settings

import cats.effect.{ExitCode, IO}
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import cats.effect.std.Console
import cats.syntax.all.*
import com.monovore.decline.{Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The settings nix/module/sandbox.nix writes.
  *
  * @param home
  *   the user's home, where the settings are now.
  * @param sandboxHome
  *   the home of the agents' sandbox (`programs.agent-sandbox.home`).
  * @param paths
  *   what to move, relative to the home.
  * @param keep
  *   what stays in the user's home, relative to the home: a path in `paths`, or in one
  *   of its directories.
  */
final case class Config(home: os.Path, sandboxHome: os.Path, paths: Vector[os.RelPath], keep: Vector[os.RelPath])
    derives upickle.default.Reader

/** What to do when something is in both homes. */
enum Conflicts:
  /** Move nothing, and say what is in both. */
  case Refuse
  /** Delete the copy in the sandbox's home, and move the user's (`--replace`). */
  case Replace

final case class Args(conflicts: Conflicts, mode: RunMode)

/** One step of the move. Each path is relative to the homes. */
enum Step:
  /** Move `path` to the same place in the sandbox's home. */
  case Move(path: os.RelPath)
  /** Delete the directory `path` from the user's home if it is empty (its contents
    * moved).
    */
  case RemoveIfEmpty(path: os.RelPath)

object Main:
  val name: CommandName = CommandName("agent-move-settings")

  val command: Command[Args] =
    Command(
      name.unwrap,
      Help("Move the settings, logins and history of a coding agent from your home into the home of its sandbox. Stop all sessions of the agent first.").unwrap
    )(
      (
        Opts
          .flag("replace", "When something is in both homes, delete the copy in the sandbox's home and move yours.")
          .as(Conflicts.Replace)
          .withDefault(Conflicts.Refuse),
        RunMode.opt
      ).mapN(Args.apply)
    )

  /** The steps that move `config.paths` from `from` (the user's home). A directory is
    * moved entry by entry if the sandbox's home has it too, or if a path in `keep` is
    * in it.
    */
  def plan(from: os.Path, config: Config): IO[Vector[Step]] = IO.blocking {
    def go(path: os.RelPath): Vector[Step] =
      val source = from / path
      if config.keep.contains(path) || !os.exists(source, followLinks = false) then Vector.empty
      else if os.isDir(source, followLinks = false) &&
        (os.isDir(config.sandboxHome / path, followLinks = false) || config.keep.exists(_.startsWith(path)))
      then os.list(source).toVector.flatMap(child => go(child.relativeTo(from))) :+ Step.RemoveIfEmpty(path)
      else Vector(Step.Move(path))
    config.paths.flatMap(go)
  }

  /** Does `step` (from `from`, the user's home, into `to`). */
  def run(from: os.Path, to: os.Path, conflicts: Conflicts)(step: Step): IO[Unit] = step match
    case Step.Move(path) =>
      IO.blocking {
        if conflicts == Conflicts.Replace then os.remove.all(to / path)
        os.makeDir.all((to / path) / os.up)
        os.move(from / path, to / path)
      } *> Console[IO].println(show"Moved ${from / path} to ${to / path}.")

    case Step.RemoveIfEmpty(path) =>
      IO.blocking(if os.list(from / path).isEmpty then os.remove(from / path): Unit)

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[Config](file).await
    val home = config.home
    val steps = plan(home, config).await
    val moved = steps.collect { case Step.Move(path) => path }
    val inBoth = IO.blocking(moved.filter(p => os.exists(config.sandboxHome / p, followLinks = false))).await

    failUnless(inBoth.isEmpty || args.conflicts == Conflicts.Replace)(
      msg"These are in both homes, so nothing moved: ${inBoth.map(config.sandboxHome / _).mkString(", ")}. Delete them from the sandbox's home, or run again with --replace."
    ).await

    args.mode match
      case RunMode.DryRun =>
        moved.traverse_(p => Console[IO].println(show"Would move ${home / p} to ${config.sandboxHome / p}.")).await

      case RunMode.Apply =>
        IO.blocking(os.makeDir.all(config.sandboxHome, perms = "rwx------")).await
        steps.traverse_(run(home, config.sandboxHome, args.conflicts)).await
    if moved.isEmpty then Console[IO].println(show"Nothing to move from ${home}.").await
    ExitCode.Success
  }
