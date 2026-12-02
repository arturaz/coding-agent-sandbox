// agent-open-url (nix/module/sandbox.nix): opens a URL in the user's browser
// (xdg-open, or macOS's open). A coding agent in the sandbox sends the URL. It opens only a login page
// of that agent (`pages`, `loginPages` in sandbox-settings.nix). agent-sandbox runs it
// outside the sandbox, one time for each URL (`Opener` in agent-sandbox). It reads the
// URL from its input. When it does not open the URL, it writes the reason on its error
// output. A login that returns to the agent on localhost gets the page that shows the
// login's code instead (`codePages`): with nono, the browser cannot reach the agent's
// localhost, and the user pastes the code into the agent.
// See docs/agent-sandbox.md.
package agentsandbox.open_url

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import org.http4s.Uri
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import agentsandbox.lib.*
import agentsandbox.lib.given

/** A URL without its query and its fragment: `https://accounts.google.com/o/oauth2/auth`. */
object LoginPage extends TextNewtype
type LoginPage = LoginPage.Type

/** A URL of a login page, with its query (the login's request). */
object LoginUrl extends TextNewtype
type LoginUrl = LoginUrl.Type

/** The URL of a page that shows the code of a login, for the user to paste into the
  * agent: `https://platform.claude.com/oauth/code/callback`.
  */
object CodePage extends TextNewtype
type CodePage = CodePage.Type

/** The page that shows the code of a login on `page`. */
final case class LoginCodePage(page: LoginPage, codePage: CodePage) derives upickle.default.Reader

/** The program that opens a URL in the user's browser. */
enum Browser derives upickle.default.Reader:
  /** Linux: xdg-open, from PATH. */
  case XdgOpen

  /** macOS: open. */
  case MacOpen

  def program: CliWord = this match
    case XdgOpen => CliWord("xdg-open")
    case MacOpen => CliWord("/usr/bin/open")

/** The settings nix/module/sandbox.nix writes.
  *
  * @param pages
  *   the login pages of the agent. Only a URL of one of these opens.
  * @param codePages
  *   for a login page, the page that shows the login's code. A URL of that login page
  *   with a `redirect_uri` on localhost gets it as its `redirect_uri`. Empty with the
  *   open network: there, the browser reaches the agent's localhost.
  */
final case class Config(pages: Vector[LoginPage], codePages: Vector[LoginCodePage], browser: Browser)
    derives upickle.default.Reader

object Main:
  val name: CommandName = CommandName("agent-open-url")

  val command = Service.configCommand(name, Help("Open a login URL of a coding agent in the sandbox in the user's browser."))

  /** The page of `url`: the URL without its query and its fragment. */
  def pageOf(url: String): LoginPage = LoginPage(url.takeWhile(c => c != '?' && c != '#'))

  /** The URL in `line`, if it is a URL of one of `pages`. Only printable ASCII: a URL
    * encodes all other characters.
    */
  def parse(pages: Vector[LoginPage], line: String): Either[Message, LoginUrl] =
    val page = pageOf(line)
    if !line.forall(c => c > ' ' && c < '\u007f') then
      Left(msg"The URL is empty, or it has a character that is not printable ASCII.")
    else if !pages.contains(page) then Left(msg"$page is not a login page of this agent. Thus the URL did not open.")
    else Right(LoginUrl(line))

  /** `url` with `codePage` as its `redirect_uri`, if its `redirect_uri` is on localhost.
    * Else `url`.
    */
  def toCodePage(url: LoginUrl, codePage: CodePage): Either[Message, LoginUrl] =
    Uri.fromString(url.unwrap).leftMap(e => msg"The URL is not valid: ${e.message}.").map { uri =>
      val toLocalhost = uri.params
        .get("redirect_uri")
        .flatMap(Uri.fromString(_).toOption)
        .flatMap(_.host)
        .exists(host => Set("localhost", "127.0.0.1").contains(host.value))
      if toLocalhost then LoginUrl(uri.withQueryParam("redirect_uri", codePage.unwrap).renderString) else url
    }

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val config = Service.parseConfig[Config](command, cliArgs).await
    val line = IO.blocking(Option(scala.io.StdIn.readLine()).getOrElse("")).liftToScript.await
    val parsed = parse(config.pages, line).orFail.await
    val codePage = config.codePages.find(_.page == pageOf(parsed.unwrap))
    val url = codePage.fold(parsed.asRight[Message])(c => toCodePage(parsed, c.codePage)).orFail.await
    val cwd = IO(os.pwd).await
    // Not its output: agent-open-url's output goes to the socket, and the agent reads
    // it as an error.
    val proc = os.proc(config.browser.program.unwrap, url.unwrap)
    val status = Proc.status(proc, cwd, stdout = Proc.devNull, stderr = Proc.devNull).liftToScript.await
    failUnless(status.isSuccess)(msg"${config.browser.program.unwrap} could not open the URL (exit status $status).").await
    ExitCode.Success
  }
