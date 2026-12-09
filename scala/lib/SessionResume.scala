// Capturing the session ID of an interactive agent session and printing a
// copy-pasteable resume command after exit.
package agentsandbox.lib

import cats.Show
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scala.scalanative.posix.{fcntl, unistd}
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.*
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import yantl.{Newtype, Validator, ValidatorRule}

/** The agent option that resumes a session by ID (for example `--resume`). */
object ResumeFlag extends TextNewtype
type ResumeFlag = ResumeFlag.Type

/** How to join [[ResumeFlag]] and the session ID on the command line. */
enum ResumeJoin derives upickle.default.Reader:
  /** Two words: `--resume <id>`. */
  case Space

  /** One word: `--conversation=<id>`. */
  case Equals

/** How to pass a session ID back to an agent when resuming. */
final case class ResumeSpec(flag: ResumeFlag, join: ResumeJoin) derives upickle.default.Reader:

  /** The command-line words that resume session `id`. */
  def argsFor(id: AgentSessionId): Vector[CliWord] = join match
    case ResumeJoin.Space  => Vector(CliWord(flag.unwrap), CliWord(id.unwrap))
    case ResumeJoin.Equals => Vector(CliWord(show"$flag=$id"))

/** A validated UUID session identifier reported by an agent's status line. */
object AgentSessionId
    extends Newtype.ValidatedOf(
      Validator.of(
        ValidatorRule.of[String, AgentSessionId.InvalidUuid](raw =>
          Option.when(!AgentSessionId.uuidPattern.matches(raw))(AgentSessionId.InvalidUuid(raw))
        )
      )
    ):
  private val uuidPattern = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$".r

  /** Validation error when text is not a UUID session identifier. */
  final case class InvalidUuid(value: String) derives CanEqual:
    override def toString: String = show"Not a UUID session ID: $value."

  given Show[AgentSessionId] = Show.show(_.unwrap)

  /** upickle reads only a UUID: else the reading fails with the error. */
  given upickle.default.ReadWriter[AgentSessionId] = upickle.default
    .readwriter[String]
    .bimap(_.unwrap, raw => parse(raw).getOrElse(throw IllegalArgumentException(InvalidUuid(raw).toString)))

  /** Parses `raw` (trimmed) as a UUID [[AgentSessionId]]. */
  def parse(raw: String): Option[AgentSessionId] = make(raw.trim).toOption
type AgentSessionId = AgentSessionId.Type

/** Host and in-sandbox paths of the per-session file holding the agent's session ID.
  *
  * @param host
  *   The file path on the host, where the wrapper reads and removes it.
  * @param inside
  *   The file path inside the sandbox, passed to the agent in `AGENT_SANDBOX_SESSION_FILE`.
  */
final case class SessionFile(host: os.Path, inside: os.Path)

object SessionResume:

  /** The outer command words for `<agent>-mode <mode>` with the flags of `variant`, any
    * `--ro`/`--rw` flags, the flags of `remoteHosts` (`--ssh-linux`, `--ssh-macos`,
    * `--scp`), and `--worker` (None: no worker).
    */
  def modePrefix(
      agent: CommandName,
      variant: ModeVariant,
      extraDirs: ExtraDirInputs,
      remoteHosts: RemoteHosts,
      worker: Option[WorkerName]
  ): Vector[CliWord] =
    Vector(CliWord(show"$agent-mode"), CliWord(variant.mode.show)) ++ variant.words ++
      extraDirs.readOnly.flatMap(d => Vector(CliWord("--ro"), CliWord(d.unwrap))) ++
      extraDirs.readWrite.flatMap(d => Vector(CliWord("--rw"), CliWord(d.unwrap))) ++
      remoteHosts.words ++
      Worker.words(worker) :+
      CliWord("--")

  /** Environment encoding `words` in [[SandboxEnvVar.ResumePrefix]]. */
  def prefixEnv(words: Vector[CliWord]): Env =
    Env(Map(SandboxEnvVar.ResumePrefix.name -> upickle.default.write(words.map(_.unwrap))))

  /** Reads and unsets [[SandboxEnvVar.ResumePrefix]] so child processes never inherit it. Falls back to
    * the basename of `SCRIPTS_COMMAND` or `fallback`.
    */
  def takePrefix(fallback: CommandName): IO[Vector[CliWord]] = Env.take(SandboxEnvVar.ResumePrefix.envVar).map { raw =>
    val fromEnv = raw
      .flatMap(text => scala.util.Try(upickle.default.read[Vector[String]](text)).toOption)
      .filter(_.nonEmpty)
      .map(_.map(CliWord(_)))
    fromEnv.getOrElse {
      val name =
        sys.env.get("SCRIPTS_COMMAND").filter(_.nonEmpty).map(os.FilePath(_).last).getOrElse(fallback.unwrap)
      Vector(CliWord(name))
    }
  }

  /** Whether stdin, stdout, and stderr are all attached to a terminal. */
  val isInteractive: IO[Boolean] =
    Terminal.stdinIsTerminal.map(in => in && Output.outToTerminal && Output.errorToTerminal)

  /** Allocates an empty 0600 regular file under `sandboxHome/.cache/agent-sandbox/sessions/<pid>`
    * and deletes it when released. Returns `None` if directory creation, symlink checks, or
    * exclusive creation fails.
    */
  def sandboxSessionFile(sandboxHome: os.Path, insideHome: os.Path, pid: Pid): Resource[IO, Option[SessionFile]] =
    val rel = os.rel / ".cache" / "agent-sandbox" / "sessions" / show"$pid"
    val host = sandboxHome / rel
    val inside = insideHome / rel
    val acquire = IO.blocking {
      scala.util.Try {
        val dir = host / os.up
        os.makeDir.all(dir, perms = "rwx------")
        val realHome = os.Path(sandboxHome.toNIO.toRealPath())
        val realDir = os.Path(dir.toNIO.toRealPath())
        if realDir != realHome / ".cache" / "agent-sandbox" / "sessions" then None
        else
          if os.exists(host, followLinks = false) then { val _ = os.remove(host) }
          Zone.acquire { implicit z =>
            val fd = fcntl.open(
              toCString(host.toString),
              fcntl.O_CREAT | fcntl.O_EXCL | fcntl.O_WRONLY | fcntl.O_NOFOLLOW,
              0x180.toUInt
            )
            if fd < 0 then None
            else
              val _ = unistd.close(fd)
              Some(SessionFile(host, inside))
          }
      }.toOption.flatten
    }
    Resource.make(acquire)(opt => opt.traverse_(f => IO.blocking { val _ = os.remove(f.host) }.handleError(_ => ())))

  /** Allocates a private temporary file outside the sandbox for unsandboxed runs and removes it on release. */
  val tempSessionFile: Resource[IO, Option[SessionFile]] =
    val acquire = IO.blocking {
      scala.util.Try {
        val file = os.temp(prefix = "agent-sandbox-session-", perms = "rw-------")
        SessionFile(file, file)
      }.toOption
    }
    Resource.make(acquire)(opt => opt.traverse_(f => IO.blocking { val _ = os.remove(f.host) }.handleError(_ => ())))

  /** Reads a validated UUID from `hostFile`, refusing symlinks, non-regular files, and hard-linked files. */
  def readSessionId(hostFile: os.Path): IO[Option[AgentSessionId]] = IO.blocking {
    Zone.acquire { implicit z =>
      val fd = fcntl.open(toCString(hostFile.toString), fcntl.O_RDONLY | fcntl.O_NOFOLLOW | fcntl.O_NONBLOCK, 0.toUInt)
      if fd < 0 then None
      else
        try
          val st = alloc[stat.stat]()
          if stat.fstat(fd, st) != 0 || stat.S_ISREG(st.st_mode) == 0 || st.st_nlink.toLong != 1L then None
          else
            val maxBytes = 128
            val buf = alloc[Byte](maxBytes)
            val n = unistd.read(fd, buf, maxBytes.toUSize)
            if n <= 0 then None
            else
              val bytes = Array.tabulate(n)(i => buf(i))
              AgentSessionId.parse(String(bytes, "UTF-8"))
        finally
          val _ = unistd.close(fd)
    }
  }

  /** Builds the shell-quoted resume command line for `prefix`, `spec`, and `id`. */
  def resumeCommand(prefix: Vector[CliWord], spec: ResumeSpec, id: AgentSessionId): CommandLine =
    CommandLine.of((prefix ++ spec.argsFor(id)).map(_.unwrap))

  /** Prints the copy-pasteable resume command to stderr when `hostFile` holds a valid session ID. */
  def printResume(prefix: Vector[CliWord], spec: ResumeSpec, hostFile: os.Path): IO[Unit] =
    readSessionId(hostFile).flatMap(
      _.traverse_ { id =>
        val cmd = resumeCommand(prefix, spec, id)
        Output.plain.errorln(show"\n${"Resume with:".styledError(Style.Bold, Style.Green)}\n$cmd")
      }
    )
