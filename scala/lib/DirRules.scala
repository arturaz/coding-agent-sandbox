// Directory access rules and safety checks for agent-sandbox, agent-dir-approve,
// agent-mode, and agent-approvals. Approved directory grants are saved outside the
// sandbox and applied when the next session starts.
package agentsandbox.lib

import cats.Show
import cats.effect.IO
import cats.syntax.all.*
import com.monovore.decline.Opts
import _root_.cps.*
import _root_.cps.monads.catsEffect.given

/** Access level for an extra directory outside the project. */
enum DirAccess(val word: String, val label: String):
  case ReadOnly extends DirAccess("ro", "read-only")

  case ReadWrite extends DirAccess("rw", "read-write")

  /** Whether this access level satisfies `needed`. */
  def satisfies(needed: DirAccess): Boolean = (this, needed) match
    case (ReadWrite, _)       => true
    case (ReadOnly, ReadOnly) => true
    case (ReadOnly, ReadWrite) => false

object DirAccess:
  given Show[DirAccess] = Show.show(_.label)

  given upickle.default.ReadWriter[DirAccess] = upickle.default.readwriter[String].bimap(
    {
      case ReadOnly  => "ReadOnly"
      case ReadWrite => "ReadWrite"
    },
    {
      case "ReadOnly"  => ReadOnly
      case "ReadWrite" => ReadWrite
      case other       => throw IllegalArgumentException(show"Unknown DirAccess: $other")
    }
  )

  def ofWord(word: String): Option[DirAccess] = values.find(_.word == word)

/** Where a directory approval rule applies. */
enum DirScope:
  case AllProjects

  case Project(root: os.Path)

  def matches(project: os.Path): Boolean = this match
    case AllProjects   => true
    case Project(root) => root == project

/** What a directory rule does for matching requests. */
enum DirRuleAction:
  case Allow(access: DirAccess)

  case Deny

/** A directory access rule from Nix settings or from saved dialog answers.
  *
  * @param path
  *   The target directory path.
  * @param scope
  *   Whether the rule applies to all projects or one project.
  */
final case class DirRule(action: DirRuleAction, path: os.Path, scope: DirScope):

  /** Canonical deduplication key for comparing Nix rules and saved rules. */
  def key: String =
    val kind = action match
      case DirRuleAction.Allow(access) => show"allow:${access.word}"
      case DirRuleAction.Deny          => "deny"
    val scopeKey = scope match
      case DirScope.AllProjects   => "*"
      case DirScope.Project(root) => root.toString
    show"$kind:$scopeKey:$path"

  /** Compact single-line JSON representation for the saved rules file. */
  def line: String = upickle.default.write(this)

  /** Whether this rule covers every directory request that `other` covers, with an action
    * that wins over or equals `other`'s. A deny rule wins over an allow rule.
    */
  def subsumes(other: DirRule): Boolean =
    val scopeCovers = (scope, other.scope) match
      case (DirScope.AllProjects, _)                        => true
      case (DirScope.Project(a), DirScope.Project(b))       => a == b
      case (DirScope.Project(_), DirScope.AllProjects)      => false
    val actionCovers = (action, other.action) match
      case (DirRuleAction.Deny, _)                                       => true
      case (DirRuleAction.Allow(a), DirRuleAction.Allow(b))              => a.satisfies(b)
      case (DirRuleAction.Allow(_), DirRuleAction.Deny)                  => false
    scopeCovers && actionCovers && other.path.startsWith(path)

  /** Whether Nix settings (`nixRules` or default `readOnlyDirs`) already supersede this
    * rule.
    */
  def supersededBy(nixRules: Vector[DirRule], readOnlyDirs: Vector[os.Path]): Boolean =
    val coveredByDefaultReadOnly = action match
      case DirRuleAction.Allow(DirAccess.ReadOnly)  => readOnlyDirs.exists(path.startsWith)
      case DirRuleAction.Allow(DirAccess.ReadWrite) => false
      case DirRuleAction.Deny                       => false
    nixRules.exists(_.subsumes(this)) || coveredByDefaultReadOnly

object DirRule:
  private final case class WireRule(
      answer: RuleAnswer,
      access: Option[DirAccess],
      path: String,
      project: Option[String]
  ) derives upickle.default.ReadWriter

  private def fromWire(wire: WireRule): Either[Message, DirRule] =
    for
      path <- Either.cond(wire.path.startsWith("/"), os.Path(wire.path), msg"Directory rule path must be absolute: ${wire.path}.")
      scope <- wire.project match
        case None => Right(DirScope.AllProjects)
        case Some(p) =>
          Either.cond(p.startsWith("/"), DirScope.Project(os.Path(p)), msg"Directory rule project must be absolute: $p.")
      action <- (wire.answer, wire.access) match
        case (RuleAnswer.Allow, Some(access)) => Right(DirRuleAction.Allow(access))
        case (RuleAnswer.Allow, None)         => Left(msg"An allow rule for $path must have an access level.")
        case (RuleAnswer.Deny, _)             => Right(DirRuleAction.Deny)
    yield DirRule(action, path, scope)

  given upickle.default.ReadWriter[DirRule] = upickle.default.readwriter[WireRule].bimap(
    rule =>
      val (answer, access) = rule.action match
        case DirRuleAction.Allow(a) => (RuleAnswer.Allow, Some(a))
        case DirRuleAction.Deny     => (RuleAnswer.Deny, None)
      val project = rule.scope match
        case DirScope.AllProjects   => None
        case DirScope.Project(root) => Some(root.toString)
      WireRule(answer, access, rule.path.toString, project),
    wire =>
      fromWire(wire) match
        case Right(rule) => rule
        case Left(why)   => throw IllegalArgumentException(why.unwrap)
  )

  /** Parses one JSONL line of a saved rules file. Returns `None` for blank or `#` lines. */
  def parseLine(line: String): Option[Either[Message, DirRule]] =
    val trimmed = line.trim
    if trimmed.isEmpty || trimmed.startsWith("#") then None
    else
      Some(
        scala.util
          .Try(upickle.default.read[WireRule](trimmed))
          .toEither
          .leftMap(e => msg"Invalid directory rule line ($trimmed): ${e.getMessage}.")
          .flatMap(fromWire)
      )

  /** Parses all lines in a saved rules file. */
  def parseAll(text: String): Vector[Either[Message, DirRule]] =
    text.linesIterator.toVector.flatMap(parseLine)

/** A directory path given on the command line (`--ro`, `--rw`). */
object DirInput extends TextNewtype
type DirInput = DirInput.Type

/** Whether `agent-sandbox` consumes per-project one-shot grants on start. */
enum OnceConsumption derives upickle.default.Reader:
  /** Delete the one-shot grant file when the session starts (real agent start). */
  case Consume

  /** Read the one-shot grant file without deleting it (`agent-shell` inspection). */
  case Keep

/** The files that a sandbox mode shows (`files` in modes.nix). */
enum ModeFiles derives upickle.default.Reader:
  /** The project, read-write. */
  case Project

  /** The project, read-only. */
  case ProjectReadOnly

  /** All of the user's home, read-only, except `homeHidden`. */
  case Home

/** Extra `--ro` and `--rw` directory arguments passed on the command line. */
final case class ExtraDirInputs(readOnly: Vector[DirInput], readWrite: Vector[DirInput]):
  def nonEmpty: Boolean = readOnly.nonEmpty || readWrite.nonEmpty

/** A directory grant passed to a session (one-shot file or CLI flags). */
final case class ExtraDir(path: os.Path, access: DirAccess) derives upickle.default.ReadWriter

/** A directory grant that has passed symlink resolution and safety validation. */
final case class VerifiedExtraDir(path: RealPath, access: DirAccess)

/** Operating system platform of the sandbox host. */
enum HostPlatform derives upickle.default.Reader:
  case Linux, Darwin

/** Paths and platform settings used to validate extra directory grants.
  *
  * @param home
  *   The user's real home directory.
  * @param homeHidden
  *   Paths in the user's home that hold credentials or histories.
  * @param protectedDirs
  *   Sandbox internal state and home directories.
  * @param readOnlyDirs
  *   Paths of the user's home mounted read-only by default.
  * @param darwinTmpDir
  *   The user's macOS `TMPDIR`, if set.
  */
final case class DirProtection(
    home: os.Path,
    homeHidden: Vector[os.Path],
    protectedDirs: Vector[os.Path],
    readOnlyDirs: Vector[os.Path],
    platform: HostPlatform,
    darwinTmpDir: Option[os.Path]
)

object DirPolicy:
  private val systemProtectedPrefixes: Vector[os.Path] = Vector(
    os.root / "etc",
    os.root / "usr",
    os.root / "bin",
    os.root / "sbin",
    os.root / "lib",
    os.root / "lib64",
    os.root / "nix",
    os.root / "var",
    os.root / "boot",
    os.root / "dev",
    os.root / "proc",
    os.root / "sys",
    os.root / "run",
    os.root / "System",
    os.root / "Library",
    os.root / "Applications",
    os.root / "private" / "etc",
    os.root / "private" / "var"
  )

  /** Resolves `path` with `Files.realPath`, falling back to `path` if it does not exist. */
  private def resolveOrKeep(path: os.Path): IO[os.Path] =
    Files.realPath(path).map(_.fold(path)(_.unwrap))

  /** Expands `~/<rest>` against `home` or validates an absolute path. */
  def expandUserPath(rawInput: DirInput, home: os.Path): Either[Message, os.Path] =
    val raw = rawInput.unwrap
    if raw.isEmpty || raw.contains('\u0000') || raw.contains('\n') || raw.contains('\r') then
      Left(msg"The directory path is empty or contains invalid control characters.")
    else if raw == "~" || raw == "~/" then
      Left(msg"Access to $home is not allowed here. Start the agent in the home mode instead.")
    else if raw.startsWith("~/") then
      scala.util.Try(home / os.RelPath(raw.drop(2))).toEither.leftMap(_ => msg"Invalid home-relative directory path: $raw.")
    else if raw.startsWith("/") then
      scala.util.Try(os.Path(raw)).toEither.leftMap(_ => msg"Invalid directory path: $raw.")
    else
      Left(msg"Directory path must be absolute or start with ~/: $raw.")

  /** Resolves a CLI directory argument (`~/...`, `/...`, or relative to `cwd`). */
  def resolveCliPath(raw: DirInput, home: os.Path, cwd: os.Path): Either[Message, os.Path] =
    val text = raw.unwrap
    if text.startsWith("/") || text.startsWith("~") then expandUserPath(raw, home)
    else if text.isEmpty || text.contains('\u0000') || text.contains('\n') || text.contains('\r') then
      Left(msg"The directory path is empty or contains invalid control characters.")
    else
      scala.util.Try(os.Path(text, cwd)).toEither.leftMap(_ => msg"Invalid directory path: $text.")

  /** Checks that `rawPath` is an existing directory and does not violate sandbox boundaries. */
  def validate(
      rawPath: os.Path,
      access: DirAccess,
      project: Option[os.Path],
      protection: DirProtection
  ): IO[Either[Message, VerifiedExtraDir]] = async[IO] {
    Files.realPath(rawPath).await match
      case None => Left(msg"Directory does not exist: $rawPath.")

      case Some(real) =>
        val isDir = IO.blocking(os.isDir(real.unwrap)).await
        if !isDir then Left(msg"Not a directory: ${real.unwrap}.")
        else
          val p = real.unwrap
          val homeReal = resolveOrKeep(protection.home).await
          val hiddenReal = protection.homeHidden.traverse(resolveOrKeep).await
          val protectedReal = protection.protectedDirs.traverse(resolveOrKeep).await
          val readOnlyReal = protection.readOnlyDirs.traverse(resolveOrKeep).await
          val projectReal = project.traverse(resolveOrKeep).await
          val darwinTmpReal = protection.darwinTmpDir.traverse(resolveOrKeep).await

          val allHidden = (protection.homeHidden ++ hiddenReal).distinct
          val allProtected = (protection.protectedDirs ++ protectedReal).distinct
          val allReadOnly = (protection.readOnlyDirs ++ readOnlyReal).distinct

          if p == os.root || homeReal.startsWith(p) || protection.home.startsWith(p) then
            Left(msg"Access to $p is not allowed: it contains $homeReal. Use the home mode instead.")
          else if allProtected.exists(prot => p.startsWith(prot)) then
            Left(msg"Access to $p is not allowed: it is inside sandbox internals.")
          else if allHidden.exists(h => p.startsWith(h)) then
            Left(msg"Access to $p is not allowed: it is a hidden credential or history path.")
          else if protection.platform == HostPlatform.Darwin &&
            (p.startsWith(os.root / "private" / "tmp") || darwinTmpReal.exists(tmp => p.startsWith(tmp)))
          then
            Left(msg"Access to $p is not allowed on macOS.")
          else if projectReal.exists(proj => p.startsWith(proj)) then
            Left(msg"Access to $p is not allowed: it is already inside the project.")
          else if access == DirAccess.ReadWrite then
            if systemProtectedPrefixes.exists(sys => p.startsWith(sys) || sys.startsWith(p)) then
              Left(msg"Read-write access to system path $p is not allowed.")
            else if (allProtected ++ allHidden ++ allReadOnly).exists(prot => prot.startsWith(p)) then
              Left(msg"Read-write access to $p is not allowed: it contains protected or read-only paths.")
            else Right(VerifiedExtraDir(real, access))
          else Right(VerifiedExtraDir(real, access))
  }

  /** Paths from `homeHidden` and `protectedDirs` that sit strictly inside any granted directory. */
  def hiddenInside(dirs: Vector[VerifiedExtraDir], protection: DirProtection): IO[Vector[os.Path]] = async[IO] {
    val candidates = protection.homeHidden ++ protection.protectedDirs
    val resolved = candidates.traverse(resolveOrKeep).await
    val all = (candidates ++ resolved).distinct
    all.filter(h => dirs.exists(d => h != d.path.unwrap && h.startsWith(d.path.unwrap)))
  }

  /** Denied rule paths (matching `project`) that sit strictly inside any granted directory. */
  def deniedInside(rules: Vector[DirRule], project: os.Path, dirs: Vector[VerifiedExtraDir]): IO[Vector[os.Path]] =
    async[IO] {
      val denies = rules.collect {
        case DirRule(DirRuleAction.Deny, path, scope) if scope.matches(project) => path
      }
      val resolved = denies.traverse(resolveOrKeep).await
      val all = (denies ++ resolved).distinct
      all.filter(h => dirs.exists(d => h != d.path.unwrap && h.startsWith(d.path.unwrap)))
    }

  /** Loads `nixRules` combined with valid rules from `savedFile`. */
  def loadRules(nixRules: Vector[DirRule], savedFile: os.Path): IO[Vector[DirRule]] =
    Files.readIfExists(savedFile).map(text => nixRules ++ text.toVector.flatMap(DirRule.parseAll).collect { case Right(r) => r })

  /** Evaluates `rules` for `target` and `needed` access in `project`. Deny wins over allow. */
  def evaluate(rules: Vector[DirRule], target: RealPath, needed: DirAccess, project: os.Path): Option[DirRuleAction] =
    val matching = rules.filter(r => r.scope.matches(project) && target.unwrap.startsWith(r.path))
    val denied = matching.exists(_.action == DirRuleAction.Deny)
    if denied then Some(DirRuleAction.Deny)
    else
      val allows = matching.collect { case DirRule(DirRuleAction.Allow(a), _, _) if a.satisfies(needed) => a }
      if allows.contains(DirAccess.ReadWrite) then Some(DirRuleAction.Allow(DirAccess.ReadWrite))
      else allows.headOption.map(DirRuleAction.Allow(_))

  /** Collects active directory grants for `project` from Nix and saved rules, excluding denied paths. */
  def activeGrants(rules: Vector[DirRule], project: os.Path): Vector[ExtraDir] =
    val matching = rules.filter(_.scope.matches(project))
    val denies = matching.collect { case DirRule(DirRuleAction.Deny, path, _) => path }
    matching.collect {
      case DirRule(DirRuleAction.Allow(access), path, _) if !denies.exists(d => path.startsWith(d)) =>
        ExtraDir(path, access)
    }

  /** Deduplicates verified directories (ReadWrite wins over ReadOnly) and sorts shallowest-first. */
  def normalize(dirs: Vector[VerifiedExtraDir]): Vector[VerifiedExtraDir] =
    dirs
      .groupBy(_.path.unwrap)
      .values
      .map { group =>
        val access = if group.exists(_.access == DirAccess.ReadWrite) then DirAccess.ReadWrite else DirAccess.ReadOnly
        VerifiedExtraDir(group.head.path, access)
      }
      .toVector
      .sortBy(d => (d.path.unwrap.segments.size, d.path.unwrap.toString))

  /** Appends `rule` to `file` with private permissions (0700 dirs, 0600 file). */
  def saveRule(file: os.Path, rule: DirRule): IO[Option[Message]] =
    Files
      .appendPrivate(file, show"${rule.line}\n")
      .as(none[Message])
      .handleError(e => msg"agent-dir-approve could not save the rule in $file: ${e.getMessage}.".some)

  /** Appends a one-shot grant `dir` to `file` with private permissions. */
  def saveOnce(file: os.Path, dir: ExtraDir): IO[Option[Message]] =
    Files
      .appendPrivate(file, show"${upickle.default.write(dir)}\n")
      .as(none[Message])
      .handleError(e => msg"agent-dir-approve could not save the next-session grant in $file: ${e.getMessage}.".some)

  /** Reads one-shot grants from `file`. Ignores missing files or malformed lines. */
  def readOnce(file: os.Path): IO[Vector[ExtraDir]] =
    Files.readIfExists(file).map {
      case None       => Vector.empty
      case Some(text) =>
        text.linesIterator.toVector
          .map(_.trim)
          .filter(_.nonEmpty)
          .flatMap(line => scala.util.Try(upickle.default.read[ExtraDir](line)).toOption)
    }

  /** Deletes the one-shot grant file after the session has accepted it. */
  def consumeOnce(file: os.Path): IO[Unit] =
    IO.blocking {
      if os.exists(file, followLinks = false) then
        val _ = os.remove(file)
    }.handleError(_ => ())

  /** Repeatable `--ro` and `--rw` directory options shared by `agent-mode` and `agent-shell`. */
  val extraDirOpts: Opts[ExtraDirInputs] =
    val ro = Opts.options[String]("ro", "Give this session read-only access to a directory.", metavar = "dir").orEmpty.map(_.toVector.map(DirInput(_)))
    val rw = Opts.options[String]("rw", "Give this session read-write access to a directory.", metavar = "dir").orEmpty.map(_.toVector.map(DirInput(_)))
    (ro, rw).mapN(ExtraDirInputs.apply)

  /** Resolves `inputs` against `home` and `cwd`. */
  def resolveInputs(inputs: ExtraDirInputs, home: os.Path, cwd: os.Path): ScriptT[Vector[ExtraDir]] =
    async[ScriptT] {
      val roDirs = inputs.readOnly.traverse(raw => resolveCliPath(raw, home, cwd).orFail.map(p => ExtraDir(p, DirAccess.ReadOnly))).await
      val rwDirs = inputs.readWrite.traverse(raw => resolveCliPath(raw, home, cwd).orFail.map(p => ExtraDir(p, DirAccess.ReadWrite))).await
      roDirs ++ rwDirs
    }

  /** Resolves `inputs` against `home` and `cwd`, returning `AGENT_SANDBOX_EXTRA_DIRS` env. */
  def extraDirsEnv(inputs: ExtraDirInputs, home: os.Path, cwd: os.Path): ScriptT[Env] =
    if !inputs.nonEmpty then Env.empty.pure[ScriptT]
    else resolveInputs(inputs, home, cwd).map(dirs => Env(Map(SandboxEnvVar.ExtraDirs.name -> upickle.default.write(dirs))))

  /** Converts `path` under `home` to `~/...` for portable Nix export. */
  def toHomePath(path: os.Path, home: os.Path): String =
    if path.startsWith(home) && path != home then show"~/${path.relativeTo(home)}"
    else path.toString
