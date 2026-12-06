// What the subcommands that a machine runs (nix/lib/scripts-command.nix: services, and commands
// like `sudo disk-alerts`) share: their settings from a JSON file Nix writes, root,
// systemd's credentials.
package agentsandbox.lib

import cats.effect.IO
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import cats.syntax.all.*
import com.monovore.decline.{Command, Opts}

/** The command line of a subcommand that its wrapper runs (nix/lib/scripts-command.nix):
  * the settings that the wrapper gives, and what the user gives.
  *
  * @param config
  *   The settings that Nix wrote for the command (JSON).
  * @param args
  *   What decline parsed from the user's arguments.
  */
final case class Configured[A](config: os.Path, args: A)

/** As [[Configured]], with the settings already read.
  *
  * @param settings
  *   The settings that Nix wrote for the command, as the command reads them.
  * @param args
  *   What decline parsed from the user's arguments.
  */
final case class WithSettings[C, A](settings: C, args: A)

object Service:

  /** A subcommand that has only the settings: the user gives no arguments. */
  def configCommand(name: CommandName, help: Help): Command[Unit] =
    Command(name.unwrap, help.unwrap)(Opts.unit)

  /** A subcommand that runs a program: the program's arguments. Its wrapper
    * (`scripts.command` with `passArgs`) puts `--` before them.
    */
  def argsCommand(name: CommandName, help: Help): Command[CliArgs] =
    Command(name.unwrap, help.unwrap)(
      Opts.arguments[String]("arg").map(a => CliArgs(a.toList)).withDefault(CliArgs(Nil))
    )

  /** Parses the command line of a subcommand that its wrapper runs. The wrapper puts
    * `--config <file>` first. This takes it off before decline parses the rest. Thus
    * `--help` and Tab completion show only what the user can give. Without
    * `--config`, `--help` works (the package's install check), and all else fails.
    */
  def parse[A](command: Command[A], args: CliArgs): ScriptT[Configured[A]] =
    parseWithSettings(_.pure[ScriptT], _ => command, args).map(w => Configured(w.settings, w.args))

  /** As [[parse]], for a command whose help shows its settings. It reads the settings
    * with `read` before decline parses the rest, and `command` makes the command from
    * them (None: without `--config`).
    */
  def parseWithSettings[C, A](
      read: os.Path => ScriptT[C],
      command: Option[C] => Command[A],
      args: CliArgs
  ): ScriptT[WithSettings[C, A]] = async[ScriptT] {
    args.unwrap match
      case "--config" :: file :: rest =>
        val settings = read(os.Path(file, os.pwd)).await
        WithSettings(settings, Cli.parse(command(Some(settings)), CliArgs(rest)).await)

      case _ =>
        val bare = command(None)
        val _ = Cli.parse(bare, args).await
        fail[WithSettings[C, A]](msg"${bare.name} has no settings. Start it with its command, which gives --config <file>.").await
  }

  /** Parses the command line of a [[configCommand]] and reads the settings it names. */
  def parseConfig[A: upickle.default.Reader](command: Command[Unit], args: CliArgs): ScriptT[A] =
    parse(command, args).flatMap(c => readConfig[A](c.config))

  /** As [[parseConfig]], for settings with paths in the user's home
    * ([[readUserConfig]]).
    */
  def parseUserConfig[A: upickle.default.Reader](command: Command[Unit], args: CliArgs): ScriptT[A] =
    parse(command, args).flatMap(c => readUserConfig[A](c.config))

  /** The settings in `file` (JSON), read as an `A`. */
  def readConfig[A: upickle.default.Reader](file: os.Path): ScriptT[A] =
    decodeConfig(file)(text => upickle.default.read[A](text))

  /** As [[readConfig]], for the settings of a user's command, which Home Manager
    * writes. In them, a string `~` or `~/<path>` is a path in the user's home. Nix does
    * not know the home when it evaluates. Thus the same settings work for each user.
    */
  def readUserConfig[A: upickle.default.Reader](file: os.Path): ScriptT[A] =
    IO(os.home).liftToScript.flatMap(home =>
      decodeConfig(file)(text => upickle.default.read[A](Json.inHome(ujson.read(text), home)))
    )

  /** The settings in `file`, read with `decode`, which can throw. */
  private def decodeConfig[A](file: os.Path)(decode: String => A): ScriptT[A] = async[ScriptT] {
    IO.blocking(decode(os.read(file)))
      .attempt
      .await
      .leftMap(e => msg"could not read the settings in $file: ${e.getMessage}.")
      .orFail
      .await
  }

  /** systemd's credential `name` (`LoadCredential`), if the service has credentials
    * (`$CREDENTIALS_DIRECTORY`).
    */
  def credential(name: CredentialName): IO[Option[os.Path]] =
    IO(sys.env.get("CREDENTIALS_DIRECTORY").map(dir => os.Path(dir) / name.unwrap))

  /** The secret in systemd's credential `name` (a password, its file's text, trimmed).
    * Fails when the service has no credentials, because `command` did not run as its
    * service.
    */
  def secretCredential(command: CommandName, name: CredentialName): ScriptT[Secret] = async[ScriptT] {
    val file = credential(name).await
      .toRight(msg"$command: no CREDENTIALS_DIRECTORY (run it as its service).")
      .orFail
      .await
    Secret(IO.blocking(os.read(file).trim).await)
  }

  /** Whether this process runs as root (its effective uid is 0). */
  val isRoot: IO[Boolean] = IO(scala.scalanative.posix.unistd.geteuid().toInt == 0)

  /** Fails with "run it with sudo." unless root. */
  def requireRoot(name: CommandName): ScriptT[Unit] = async[ScriptT] {
    failUnless(isRoot.await)(msg"$name: run it with sudo.").await
  }

/** A path in the settings (an absolute one, as Nix writes them). */
given upickle.default.Reader[os.Path] = upickle.default.reader[String].map(os.Path(_))

/** Writes a path as a JSON string. */
given upickle.default.Writer[os.Path] = upickle.default.writer[String].comap(_.toString)

/** A command in the settings (a list of words), e.g. one the module runs. */
given upickle.default.Reader[CommandWords] = upickle.default.reader[Vector[String]].map(CommandWords(_))

/** Environment variables in the settings (an object of names and values). */
given upickle.default.Reader[Env] = upickle.default.reader[Map[String, String]].map(Env(_))

/** A relative path in the settings. */
given upickle.default.Reader[os.RelPath] = upickle.default.reader[String].map(os.RelPath(_))

/** The machine's name (`networking.hostName`), for e-mails' subjects. */
object MachineName extends TextNewtype
type MachineName = MachineName.Type

/** A percentage. */
object Percent extends IntNewtype
type Percent = Percent.Type

/** A command's name, as a person types it: `disk-alerts`, `deploy`. */
object CommandName extends TextNewtype
type CommandName = CommandName.Type

/** A systemd credential's name (`LoadCredential=<name>:...`): `token`. */
object CredentialName extends TextNewtype
type CredentialName = CredentialName.Type
