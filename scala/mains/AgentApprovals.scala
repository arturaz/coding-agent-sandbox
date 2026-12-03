// agent-approvals (nix/module/approvals.nix): prints the rules that the answers
// "always" of the approval dialog saved (`approvals.saved`) as Nix, for the option
// `programs.agent-sandbox.approvals.rules`. A rule that the Nix settings already have
// is not in the output. A line that is not a rule is a comment in the output. It
// changes no file: the user copies the output into the settings, and then removes the
// lines from the saved files. Run it outside the sandbox. See docs/agent-sandbox.md.
package agentsandbox.approvals

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** An agent and profile (`claude`, `claude-work`, `agent-shell`).
  *
  * @param rules
  *   Its rules in the Nix settings.
  * @param saved
  *   The file of its saved rules (`ApprovalRule.parse`).
  */
final case class Instance(name: CommandName, rules: Vector[ApprovalRule], saved: os.Path) derives upickle.default.Reader

/** The settings nix/module/approvals.nix writes. A path in them can start with `~`. */
final case class Config(instances: Vector[Instance]) derives upickle.default.Reader

/** The lines of a saved file, read. */
final case class Saved(instance: Instance, rules: Vector[ApprovalRule], wrong: Vector[Message])

object Main:
  val name: CommandName = CommandName("agent-approvals")

  val command = Service.configCommand(
    name,
    Help(
      "Print the rules that the answers \"always\" of the approval dialog saved, as Nix for programs.agent-sandbox.approvals.rules. It changes no file."
    )
  )

  /** The saved rules of `instance` that its Nix settings do not have. */
  def saved(instance: Instance, text: String): Saved =
    val inNix = instance.rules.map(_.line).toSet
    val lines = ApprovalRule.parseAll(text)
    Saved(
      instance,
      lines.collect { case Right(rule) if !inNix.contains(rule.line) => rule }.distinctBy(_.line),
      lines.collect { case Left(why) => why }
    )

  /** One rule as a Nix attribute set: `{ method = "GET"; path = "/v1"; }`. */
  def nixRule(rule: ApprovalRule): String =
    val fields = rule.method.map(m => show"method = ${NixText.string(m.unwrap)};").toVector ++
      Option.unless(rule.allPaths)(show"path = ${NixText.string(rule.paths.unwrap)};")
    if fields.isEmpty then "{ }" else fields.mkString("{ ", " ", " }")

  /** The rules of one instance, by destination, in Nix, indented by `indent`. */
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

  /** The output: one Nix attribute for all instances with saved rules. */
  def nix(all: Vector[Saved]): String =
    val parts = all.sortBy(_.instance.name.unwrap).flatMap(nixInstance(_, "  "))
    val files = all.filter(s => s.rules.nonEmpty).map(s => show"#   ${s.instance.saved}")
    if parts.isEmpty then "# No saved rules that the Nix settings do not have.\n"
    else
      (Vector(
        "# The saved rules of the approval dialog. Add them to your settings. After you apply",
        "# the settings, remove these lines from the saved files:"
      ) ++ files ++ Vector("programs.agent-sandbox.approvals.rules = {") ++ parts ++ Vector("};")).mkString("", "\n", "\n")

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseUserConfig[Config](command, cliArgs).await
    val all = config.instances.traverse(i => Files.readIfExists(i.saved).map(text => saved(i, text.getOrElse("")))).liftToScript.await
    Output.plain.print(nix(all)).liftToScript.await
    ExitCode.Success
  }
