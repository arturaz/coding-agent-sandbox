// agent-approvals (nix/module/approvals.nix): shows the rules that the answers
// "always" of the approval dialogs saved (`approvals.saved`, `approvals.dirs.saved` and
// `approvals.ssh.saved`) as Nix, grouped into active rules and rules already superseded
// by Nix settings (`show`, the default). `cleanup` removes superseded rules from the
// saved files. A line that is not a rule stays in the file and shows as a comment. Run
// it outside the sandbox. See docs/agent-sandbox.md.
package agentsandbox.approvals

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** What `agent-approvals` does. */
enum Action:
  /** Print saved rules as Nix, grouped into active and superseded by Nix. */
  case Show

  /** Remove saved rules that Nix settings already cover. */
  case Cleanup

/** Whether a rendered section shows active saved rules or rules superseded by Nix. */
enum RuleGroup:
  case Active

  case Superseded

/** How many superseded rule lines `cleanup` removed from one file. */
object RemovedCount extends IntNewtype
type RemovedCount = RemovedCount.Type

/** A saved file that `cleanup` updated. */
final case class CleanedFile(file: os.Path, removed: RemovedCount)

/** An agent and profile (`claude`, `claude-work`).
  *
  * @param rules
  *   Its network rules in the Nix settings.
  * @param domains
  *   Its allowed proxy domains in the Nix settings (`domains` + agent's `domains`).
  * @param saved
  *   The file of its saved network rules (`ApprovalRule.parse`).
  * @param dirRules
  *   Its directory rules in the Nix settings.
  * @param dirSaved
  *   The file of its saved directory rules (`DirRule.parseLine`).
  * @param sshRules
  *   Its rules of commands on remote hosts in the Nix settings.
  * @param sshSaved
  *   The file of its saved rules of commands on remote hosts (`SshRule.parseLine`).
  */
final case class Instance(
    name: CommandName,
    rules: Vector[ApprovalRule],
    domains: Vector[DomainAccess],
    saved: os.Path,
    dirRules: Vector[DirRule],
    dirSaved: os.Path,
    sshRules: Vector[SshRule],
    sshSaved: os.Path
) derives upickle.default.Reader

/** The settings nix/module/approvals.nix writes. A path in them can start with `~`. */
final case class Config(
    instances: Vector[Instance],
    readOnlyDirs: Vector[os.Path],
    remoteRules: RemoteRules
) derives upickle.default.Reader

/** The lines of a saved network rules file, split into active and superseded by Nix. */
final case class Saved(
    instance: Instance,
    active: Vector[ApprovalRule],
    superseded: Vector[ApprovalRule],
    wrong: Vector[Message]
)

/** The lines of a saved directory rules file, split into active and superseded by Nix. */
final case class SavedDirs(
    instance: Instance,
    active: Vector[DirRule],
    superseded: Vector[DirRule],
    wrong: Vector[Message]
)

/** The lines of a saved file of rules of commands on remote hosts, split into active and
  * superseded by Nix.
  */
final case class SavedSsh(
    instance: Instance,
    active: Vector[SshRule],
    superseded: Vector[SshRule],
    wrong: Vector[Message]
)

object Main:
  val name: CommandName = CommandName("agent-approvals")

  val command: Command[Action] =
    val showCommand = Opts.subcommand(
      "show",
      "Print the saved rules as Nix, grouped into active and superseded by Nix."
    )(Opts(Action.Show))
    val cleanupCommand = Opts.subcommand(
      "cleanup",
      "Remove saved rules that Nix settings already cover."
    )(Opts(Action.Cleanup))
    Command(
      name.unwrap,
      "Show or clean up saved approval rules. Defaults to show."
    )(showCommand.orElse(cleanupCommand).withDefault(Action.Show))

  /** The saved network rules of `instance`, split into active and superseded by Nix. */
  def saved(instance: Instance, text: String): Saved =
    val lines = ApprovalRule.parseAll(text)
    val parsed = lines.collect { case Right(rule) => rule }.distinctBy(_.line)
    val (superseded, active) = parsed.partition(_.supersededBy(instance.rules, instance.domains))
    Saved(instance, active, superseded, lines.collect { case Left(why) => why })

  /** The saved directory rules of `instance`, split into active and superseded by Nix. */
  def savedDirs(instance: Instance, readOnlyDirs: Vector[os.Path], text: String): SavedDirs =
    val lines = DirRule.parseAll(text)
    val parsed = lines.collect { case Right(rule) => rule }.distinctBy(_.key)
    val (superseded, active) = parsed.partition(_.supersededBy(instance.dirRules, readOnlyDirs))
    SavedDirs(instance, active, superseded, lines.collect { case Left(why) => why })

  /** The saved rules of commands on remote hosts of `instance`, split into active and
    * superseded by Nix.
    */
  def savedSsh(instance: Instance, remoteRules: RemoteRules, text: String): SavedSsh =
    val lines = SshRule.parseAll(text)
    val parsed = lines.collect { case Right(rule) => rule }.distinctBy(_.line)
    val (superseded, active) = parsed.partition(_.supersededBy(instance.sshRules, remoteRules))
    SavedSsh(instance, active, superseded, lines.collect { case Left(why) => why })

  /** The rules of commands on remote hosts of one instance, by host, in Nix, indented
    * by `indent`. Each rule is a list of words.
    */
  def nixSshInstance(instance: Instance, rules: Vector[SshRule], wrong: Vector[Message], indent: String): Vector[String] =
    val bad = wrong.map(why => show"$indent# Not a rule in ${instance.sshSaved}: $why")
    val byHost = rules.groupBy(_.hosts.text).toVector.sortBy((host, _) => host)
    val body = byHost.flatMap { (host, hostRules) =>
      val list = (word: String, of: Vector[SshRule]) =>
        Option
          .when(of.nonEmpty)(
            show"$indent    $word = [ ${of.map(r => r.pattern.words.map(w => NixText.string(w.unwrap)).mkString("[ ", " ", " ]")).mkString(" ")} ];"
          )
          .toVector
      val (denies, allows) = hostRules.partition(rule =>
        rule.answer match
          case RuleAnswer.Deny => true

          case RuleAnswer.Allow => false
      )
      Vector(show"$indent  ${NixText.string(host)} = {") ++ list("allow", allows) ++ list("deny", denies) ++ Vector(show"$indent  };")
    }
    bad ++ Option.when(body.nonEmpty)(Vector(show"$indent${instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

  /** One rule as a Nix attribute set: `{ method = "GET"; path = "/v1"; }`. */
  def nixRule(rule: ApprovalRule): String =
    val fields = rule.method.map(m => show"method = ${NixText.string(m.unwrap)};").toVector ++
      Option.unless(rule.allPaths)(show"path = ${NixText.string(rule.paths.unwrap)};")
    if fields.isEmpty then "{ }" else fields.mkString("{ ", " ", " }")

  /** The network rules of one instance, by destination, in Nix, indented by `indent`. */
  def nixInstance(instance: Instance, rules: Vector[ApprovalRule], wrong: Vector[Message], indent: String): Vector[String] =
    val bad = wrong.map(why => show"$indent# Not a rule in ${instance.saved}: $why")
    val byDestination = rules.groupBy(_.to.unwrap).toVector.sortBy((to, _) => to)
    val body = byDestination.flatMap { (to, destRules) =>
      val list = (word: String, of: Vector[ApprovalRule]) =>
        Option.when(of.nonEmpty)(show"$indent    $word = [ ${of.map(nixRule).mkString(" ")} ];").toVector
      val (denies, allows) = destRules.partition(rule =>
        rule.answer match
          case RuleAnswer.Deny => true

          case RuleAnswer.Allow => false
      )
      Vector(show"$indent  ${NixText.string(to)} = {") ++ list("allow", allows) ++ list("deny", denies) ++ Vector(show"$indent  };")
    }
    bad ++ Option.when(body.nonEmpty)(Vector(show"$indent${instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

  /** Renders a list of paths for one directory rule group (`readOnly`, `readWrite`, `deny`). */
  def nixDirBucket(rules: Vector[DirRule], indent: String, home: os.Path): Vector[String] =
    val ro = rules.collect { case DirRule(DirRuleAction.Allow(DirAccess.ReadOnly), p, _) => p }.distinct
    val rw = rules.collect { case DirRule(DirRuleAction.Allow(DirAccess.ReadWrite), p, _) => p }.distinct
    val deny = rules.collect { case DirRule(DirRuleAction.Deny, p, _) => p }.distinct
    val renderList = (attr: String, paths: Vector[os.Path]) =>
      Option.when(paths.nonEmpty)(
        show"$indent$attr = [ ${paths.sortBy(_.toString).map(p => NixText.string(DirPolicy.toHomePath(p, home))).mkString(" ")} ];"
      ).toVector
    renderList("readOnly", ro) ++ renderList("readWrite", rw) ++ renderList("deny", deny)

  /** The directory rules of one instance in Nix, indented by `indent`. */
  def nixDirInstance(instance: Instance, rules: Vector[DirRule], wrong: Vector[Message], indent: String, home: os.Path): Vector[String] =
    val bad = wrong.map(why => show"$indent# Not a rule in ${instance.dirSaved}: $why")
    val (allProj, perProj) = rules.partition(rule =>
      rule.scope match
        case DirScope.AllProjects => true

        case DirScope.Project(_) => false
    )
    val allBlock =
      val lines = nixDirBucket(allProj, show"$indent    ", home)
      if lines.isEmpty then Vector.empty
      else Vector(show"$indent  allProjects = {") ++ lines ++ Vector(show"$indent  };")
    val projects = perProj
      .collect { case r @ DirRule(_, _, DirScope.Project(root)) => (root, r) }
      .groupBy(_._1)
      .toVector
      .sortBy((root, _) => root.toString)
      .flatMap { (root, pairs) =>
        val lines = nixDirBucket(pairs.map(_._2), show"$indent      ", home)
        if lines.isEmpty then Vector.empty
        else Vector(show"$indent    ${NixText.string(DirPolicy.toHomePath(root, home))} = {") ++ lines ++ Vector(show"$indent    };")
      }
    val projectsBlock =
      if projects.isEmpty then Vector.empty
      else Vector(show"$indent  projects = {") ++ projects ++ Vector(show"$indent  };")
    val body = allBlock ++ projectsBlock
    bad ++ Option.when(body.nonEmpty)(Vector(show"$indent${instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

  /** Renders one group (active or superseded) as Nix blocks. Superseded blocks are
    * commented out so the full output remains valid Nix when wrapped in `{ ... }`.
    */
  def groupLines(
      all: Vector[Saved],
      allDirs: Vector[SavedDirs],
      allSsh: Vector[SavedSsh],
      home: os.Path,
      group: RuleGroup
  ): Vector[String] =
    val (selectNet, selectDir, selectSsh, withWrong) = group match
      case RuleGroup.Active =>
        ((s: Saved) => s.active, (s: SavedDirs) => s.active, (s: SavedSsh) => s.active, true)

      case RuleGroup.Superseded =>
        ((s: Saved) => s.superseded, (s: SavedDirs) => s.superseded, (s: SavedSsh) => s.superseded, false)

    def block(header: Vector[String], files: Vector[os.Path], option: String, parts: Vector[String]): Vector[String] =
      if parts.isEmpty then Vector.empty
      else
        val fileComments = files.map(f => show"#   $f")
        val nixLines = Vector(show"$option = {") ++ parts ++ Vector("};")
        val rendered = group match
          case RuleGroup.Active => header ++ fileComments ++ nixLines

          case RuleGroup.Superseded => fileComments ++ nixLines.map(line => show"# $line")
        rendered

    val netParts = all.sortBy(_.instance.name.unwrap).flatMap(s =>
      nixInstance(s.instance, selectNet(s), if withWrong then s.wrong else Vector.empty, "  ")
    )
    val netFiles = all.filter(s => selectNet(s).nonEmpty).map(_.instance.saved)
    val netBlock = block(
      Vector(
        "# The saved rules of the approval dialog. Add them to your settings, apply, then run",
        "# `agent-approvals cleanup`."
      ),
      netFiles,
      "programs.agent-sandbox.approvals.rules",
      netParts
    )

    val dirParts = allDirs.sortBy(_.instance.name.unwrap).flatMap(s =>
      nixDirInstance(s.instance, selectDir(s), if withWrong then s.wrong else Vector.empty, "  ", home)
    )
    val dirFiles = allDirs.filter(s => selectDir(s).nonEmpty).map(_.instance.dirSaved)
    val dirBlock = block(
      Vector(
        "# The saved directory rules of the approval dialog. Add them to your settings, apply,",
        "# then run `agent-approvals cleanup`."
      ),
      dirFiles,
      "programs.agent-sandbox.approvals.dirs.rules",
      dirParts
    )

    val sshParts = allSsh.sortBy(_.instance.name.unwrap).flatMap(s =>
      nixSshInstance(s.instance, selectSsh(s), if withWrong then s.wrong else Vector.empty, "  ")
    )
    val sshFiles = allSsh.filter(s => selectSsh(s).nonEmpty).map(_.instance.sshSaved)
    val sshBlock = block(
      Vector(
        "# The saved rules of the ssh dialog. Add them to your settings, apply, then run",
        "# `agent-approvals cleanup`."
      ),
      sshFiles,
      "programs.agent-sandbox.approvals.ssh.rules",
      sshParts
    )

    val blocks = Vector(netBlock, dirBlock, sshBlock).filter(_.nonEmpty)
    if blocks.isEmpty then Vector.empty
    else
      val title = group match
        case RuleGroup.Active => "# Active:"

        case RuleGroup.Superseded => "# Superseded by Nix (run `agent-approvals cleanup` to remove them):"
      val joined: Vector[String] = blocks.reduce((a, b) => a ++ Vector("") ++ b)
      Vector(title) ++ joined

  /** The output of `show`: Nix blocks grouped into active and superseded by Nix. */
  def nix(all: Vector[Saved], allDirs: Vector[SavedDirs], allSsh: Vector[SavedSsh], home: os.Path): String =
    val sections = Vector(
      groupLines(all, allDirs, allSsh, home, RuleGroup.Active),
      groupLines(all, allDirs, allSsh, home, RuleGroup.Superseded)
    ).filter(_.nonEmpty)
    val combined =
      if sections.isEmpty then Vector("# No saved rules.")
      else sections.reduce((a, b) => a ++ Vector("") ++ b)
    combined.mkString("", "\n", "\n")

  /** Removes lines in `file` whose parsed rule satisfies `isSuperseded`. Keeps active
    * rules, comments, and malformed lines. Removes `file` when no non-blank lines remain.
    */
  def cleanFile[A](
      file: os.Path,
      parse: String => Option[Either[Message, A]],
      isSuperseded: A => Boolean
  ): IO[RemovedCount] =
    Files.readIfExists(file).flatMap {
      case None => IO.pure(RemovedCount(0))

      case Some(text) =>
        val lines = text.linesIterator.toVector
        val (removed, kept) = lines.partition(line => parse(line).exists(_.exists(isSuperseded)))
        if removed.isEmpty then IO.pure(RemovedCount(0))
        else
          val update =
            if kept.forall(_.trim.isEmpty) then IO.blocking(os.remove(file)).void
            else Files.writeWholePrivate(file, kept.mkString("", "\n", "\n"))
          update.as(RemovedCount(removed.size))
    }

  /** Removes all saved rules superseded by Nix settings for `config`. */
  def cleanup(config: Config): IO[Vector[CleanedFile]] =
    config.instances.flatTraverse { i =>
      Vector(
        cleanFile(i.saved, ApprovalRule.parse, _.supersededBy(i.rules, i.domains)).map(CleanedFile(i.saved, _)),
        cleanFile(i.dirSaved, DirRule.parseLine, _.supersededBy(i.dirRules, config.readOnlyDirs)).map(CleanedFile(i.dirSaved, _)),
        cleanFile(i.sshSaved, SshRule.parseLine, _.supersededBy(i.sshRules, config.remoteRules)).map(CleanedFile(i.sshSaved, _))
      ).sequence
    }.map(_.filter(_.removed.unwrap > 0))

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val parsed = Service.parse(command, cliArgs).await
    val config = Service.readUserConfig[Config](parsed.config).await
    parsed.args match
      case Action.Show =>
        val home = IO(os.home).liftToScript.await
        val all = config.instances.traverse(i => Files.readIfExists(i.saved).map(text => saved(i, text.getOrElse("")))).liftToScript.await
        val allDirs = config.instances.traverse(i => Files.readIfExists(i.dirSaved).map(text => savedDirs(i, config.readOnlyDirs, text.getOrElse("")))).liftToScript.await
        val allSsh = config.instances.traverse(i => Files.readIfExists(i.sshSaved).map(text => savedSsh(i, config.remoteRules, text.getOrElse("")))).liftToScript.await
        Output.plain.print(nix(all, allDirs, allSsh, home)).liftToScript.await

      case Action.Cleanup =>
        val cleaned = cleanup(config).liftToScript.await
        if cleaned.isEmpty then Output.plain.println("No superseded rules to remove.").liftToScript.await
        else
          cleaned.traverse_ { c =>
            val noun = if c.removed.unwrap == 1 then "rule" else "rules"
            Output.plain.println(show"Removed ${c.removed} $noun from ${c.file}.")
          }.liftToScript.await
    ExitCode.Success
  }
