// agent-approvals (nix/module/approvals.nix): prints the rules that the answers
// "always" of the approval dialogs saved (`approvals.saved`, `approvals.dirs.saved` and
// `approvals.ssh.saved`) as Nix, for `programs.agent-sandbox.approvals.rules`,
// `programs.agent-sandbox.approvals.dirs.rules` and
// `programs.agent-sandbox.approvals.ssh.rules`. A rule that the Nix settings already
// have is not in the output. A line that is not a rule is a comment in the output. It
// changes no file: the user copies the output into the settings, and then removes the
// lines from the saved files. Run it outside the sandbox. See docs/agent-sandbox.md.
package agentsandbox.approvals

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** An agent and profile (`claude`, `claude-work`).
  *
  * @param rules
  *   Its network rules in the Nix settings.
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
    saved: os.Path,
    dirRules: Vector[DirRule],
    dirSaved: os.Path,
    sshRules: Vector[SshRule],
    sshSaved: os.Path
) derives upickle.default.Reader

/** The settings nix/module/approvals.nix writes. A path in them can start with `~`. */
final case class Config(instances: Vector[Instance]) derives upickle.default.Reader

/** The lines of a saved network rules file, read. */
final case class Saved(instance: Instance, rules: Vector[ApprovalRule], wrong: Vector[Message])

/** The lines of a saved directory rules file, read. */
final case class SavedDirs(instance: Instance, rules: Vector[DirRule], wrong: Vector[Message])

/** The lines of a saved file of rules of commands on remote hosts, read. */
final case class SavedSsh(instance: Instance, rules: Vector[SshRule], wrong: Vector[Message])

object Main:
  val name: CommandName = CommandName("agent-approvals")

  val command = Service.configCommand(
    name,
    Help(
      "Print the rules that the approval dialogs saved, as Nix for programs.agent-sandbox.approvals. It changes no file."
    )
  )

  /** The saved network rules of `instance` that its Nix settings do not have. */
  def saved(instance: Instance, text: String): Saved =
    val inNix = instance.rules.map(_.line).toSet
    val lines = ApprovalRule.parseAll(text)
    Saved(
      instance,
      lines.collect { case Right(rule) if !inNix.contains(rule.line) => rule }.distinctBy(_.line),
      lines.collect { case Left(why) => why }
    )

  /** The saved directory rules of `instance` that its Nix settings do not have. */
  def savedDirs(instance: Instance, text: String): SavedDirs =
    val inNix = instance.dirRules.map(_.key).toSet
    val lines = DirRule.parseAll(text)
    SavedDirs(
      instance,
      lines.collect { case Right(rule) if !inNix.contains(rule.key) => rule }.distinctBy(_.key),
      lines.collect { case Left(why) => why }
    )

  /** The saved rules of commands on remote hosts of `instance` that its Nix settings do
    * not have.
    */
  def savedSsh(instance: Instance, text: String): SavedSsh =
    val inNix = instance.sshRules.map(_.line).toSet
    val lines = SshRule.parseAll(text)
    SavedSsh(
      instance,
      lines.collect { case Right(rule) if !inNix.contains(rule.line) => rule }.distinctBy(_.line),
      lines.collect { case Left(why) => why }
    )

  /** The rules of commands on remote hosts of one instance, by host, in Nix, indented
    * by `indent`. Each rule is a list of words.
    */
  def nixSshInstance(s: SavedSsh, indent: String): Vector[String] =
    val wrong = s.wrong.map(why => show"$indent# Not a rule in ${s.instance.sshSaved}: $why")
    val byHost = s.rules.groupBy(_.hosts.text).toVector.sortBy((host, _) => host)
    val body = byHost.flatMap { (host, rules) =>
      val list = (word: String, of: Vector[SshRule]) =>
        Option
          .when(of.nonEmpty)(
            show"$indent    $word = [ ${of.map(r => r.pattern.words.map(w => NixText.string(w.unwrap)).mkString("[ ", " ", " ]")).mkString(" ")} ];"
          )
          .toVector
      val (denies, allows) = rules.partition(rule =>
        rule.answer match
          case RuleAnswer.Deny => true

          case RuleAnswer.Allow => false
      )
      Vector(show"$indent  ${NixText.string(host)} = {") ++ list("allow", allows) ++ list("deny", denies) ++ Vector(show"$indent  };")
    }
    wrong ++ Option.when(body.nonEmpty)(Vector(show"$indent${s.instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

  /** One rule as a Nix attribute set: `{ method = "GET"; path = "/v1"; }`. */
  def nixRule(rule: ApprovalRule): String =
    val fields = rule.method.map(m => show"method = ${NixText.string(m.unwrap)};").toVector ++
      Option.unless(rule.allPaths)(show"path = ${NixText.string(rule.paths.unwrap)};")
    if fields.isEmpty then "{ }" else fields.mkString("{ ", " ", " }")

  /** The network rules of one instance, by destination, in Nix, indented by `indent`. */
  def nixInstance(s: Saved, indent: String): Vector[String] =
    val wrong = s.wrong.map(why => show"$indent# Not a rule in ${s.instance.saved}: $why")
    val byDestination = s.rules.groupBy(_.to.unwrap).toVector.sortBy((to, _) => to)
    val body = byDestination.flatMap { (to, rules) =>
      val list = (word: String, of: Vector[ApprovalRule]) =>
        Option.when(of.nonEmpty)(show"$indent    $word = [ ${of.map(nixRule).mkString(" ")} ];").toVector
      val (denies, allows) = rules.partition(rule =>
        rule.answer match
          case RuleAnswer.Deny => true

          case RuleAnswer.Allow => false
      )
      Vector(show"$indent  ${NixText.string(to)} = {") ++ list("allow", allows) ++ list("deny", denies) ++ Vector(show"$indent  };")
    }
    wrong ++ Option.when(body.nonEmpty)(Vector(show"$indent${s.instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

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
  def nixDirInstance(s: SavedDirs, indent: String, home: os.Path): Vector[String] =
    val wrong = s.wrong.map(why => show"$indent# Not a rule in ${s.instance.dirSaved}: $why")
    val (allProj, perProj) = s.rules.partition(_.scope == DirScope.AllProjects)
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
    wrong ++ Option.when(body.nonEmpty)(Vector(show"$indent${s.instance.name.unwrap} = {") ++ body ++ Vector(show"$indent};")).toVector.flatten

  /** The output: Nix blocks for all instances with saved network, directory or ssh
    * rules.
    */
  def nix(all: Vector[Saved], allDirs: Vector[SavedDirs], allSsh: Vector[SavedSsh], home: os.Path): String =
    val parts = all.sortBy(_.instance.name.unwrap).flatMap(nixInstance(_, "  "))
    val files = all.filter(s => s.rules.nonEmpty).map(s => show"#   ${s.instance.saved}")
    val netBlock =
      if parts.isEmpty then Vector.empty
      else
        Vector(
          "# The saved rules of the approval dialog. Add them to your settings. After you apply",
          "# the settings, remove these lines from the saved files:"
        ) ++ files ++ Vector("programs.agent-sandbox.approvals.rules = {") ++ parts ++ Vector("};")

    val dirParts = allDirs.sortBy(_.instance.name.unwrap).flatMap(nixDirInstance(_, "  ", home))
    val dirFiles = allDirs.filter(s => s.rules.nonEmpty).map(s => show"#   ${s.instance.dirSaved}")
    val dirBlock =
      if dirParts.isEmpty then Vector.empty
      else
        Vector(
          "# The saved directory rules of the approval dialog. Add them to your settings.",
          "# After you apply the settings, remove these lines from the saved files:"
        ) ++ dirFiles ++ Vector("programs.agent-sandbox.approvals.dirs.rules = {") ++ dirParts ++ Vector("};")

    val sshParts = allSsh.sortBy(_.instance.name.unwrap).flatMap(nixSshInstance(_, "  "))
    val sshFiles = allSsh.filter(s => s.rules.nonEmpty).map(s => show"#   ${s.instance.sshSaved}")
    val sshBlock =
      if sshParts.isEmpty then Vector.empty
      else
        Vector(
          "# The saved rules of the ssh dialog. Add them to your settings. After you apply",
          "# the settings, remove these lines from the saved files:"
        ) ++ sshFiles ++ Vector("programs.agent-sandbox.approvals.ssh.rules = {") ++ sshParts ++ Vector("};")

    val blocks = Vector(netBlock, dirBlock, sshBlock).filter(_.nonEmpty)
    val combined =
      if blocks.isEmpty then Vector("# No saved rules that the Nix settings do not have.")
      else blocks.reduce((a, b) => a ++ Vector("") ++ b)
    combined.mkString("", "\n", "\n")

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    val home = IO(os.home).liftToScript.await
    val all = config.instances.traverse(i => Files.readIfExists(i.saved).map(text => saved(i, text.getOrElse("")))).liftToScript.await
    val allDirs = config.instances.traverse(i => Files.readIfExists(i.dirSaved).map(text => savedDirs(i, text.getOrElse("")))).liftToScript.await
    val allSsh = config.instances.traverse(i => Files.readIfExists(i.sshSaved).map(text => savedSsh(i, text.getOrElse("")))).liftToScript.await
    Output.plain.print(nix(all, allDirs, allSsh, home)).liftToScript.await
    ExitCode.Success
  }
