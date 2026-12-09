// Unit tests of the rules of scp (scala/lib/ScpRule.scala), of the paths of scp's
// arguments, and of the request that agent-scp makes of them (scala/lib/Scp.scala).
package agentsandbox.lib

import weaver.*

object ScpRuleTest extends FunSuite:

  private def host(text: String): SshDestination = SshDestination.parse(text).fold(why => throw IllegalStateException(why.unwrap), identity)

  private def remote(text: String): RemotePath = RemotePath.parse(text).fold(why => throw IllegalStateException(why.unwrap), identity)

  private def pattern(text: String): FilePattern = FilePattern.parse(text).fold(why => throw IllegalStateException(why.unwrap), identity)

  private def request(
      direction: ScpDirection = ScpDirection.Upload,
      recursion: ScpRecursion = ScpRecursion.Single,
      local: String = "/home/u/project/dist/app.tar",
      path: String = "~/releases/app.tar",
      to: String = "web"
  ): ScpRequest = ScpRequest(host(to), direction, recursion, ScpPreserve.Default, os.Path(local), remote(path))

  private def rule(
      answer: RuleAnswer = RuleAnswer.Allow,
      hosts: SshHosts = SshHosts.Only(host("web")),
      direction: ScpDirection = ScpDirection.Upload,
      recursion: ScpRecursion = ScpRecursion.Single,
      local: String = "/home/u/project/dist/*",
      path: String = "~/releases/**"
  ): ScpRule = ScpRule(answer, hosts, direction, recursion, pattern(local), pattern(path))

  test("a rule covers its host, direction and paths") {
    expect(rule().covers(request())) and
      expect(rule(hosts = SshHosts.All).covers(request(to = "other"))) and
      expect(!rule().covers(request(to = "other"))) and
      expect(!rule(direction = ScpDirection.Download).covers(request())) and
      expect(!rule().covers(request(local = "/home/u/project/dist/sub/app.tar"))) and
      expect(!rule().covers(request(path = "~/other/app.tar"))) and
      expect(!rule(path = "/srv/**").covers(request(path = "~/srv/a")))
  }

  test("a rule without -r does not cover a copy with -r, a rule with -r covers both") {
    expect(!rule().covers(request(recursion = ScpRecursion.Recursive))) and
      expect(rule(recursion = ScpRecursion.Recursive).covers(request(recursion = ScpRecursion.Recursive))) and
      expect(rule(recursion = ScpRecursion.Recursive).covers(request()))
  }

  test("a deny rule wins") {
    val rules = Vector(rule(), rule(answer = RuleAnswer.Deny, path = "~/releases/app.tar"))
    expect(ScpRule.decide(rules, request()) == Some(RuleAnswer.Deny)) and
      expect(ScpRule.decide(rules, request(path = "~/releases/b.tar")) == Some(RuleAnswer.Allow)) and
      expect(ScpRule.decide(rules, request(to = "other")) == None)
  }

  test("a rule goes into a line and back") {
    val r = rule(recursion = ScpRecursion.Recursive)
    expect(RuleLines.parseLine[ScpRule](upickle.default.write(r), Noun("an scp rule")) == Some(Right(r)))
  }

  test("the rule of the editor must cover the copy") {
    val copy = request()
    expect(ScpRule.fromEditor(ScpRule.editorText(copy), copy).map(_.covers(copy)) == Right(true)) and
      expect(ScpRule.fromEditor(CommandLine("* upload /home/u/** ~/releases/**"), copy).isRight) and
      expect(ScpRule.fromEditor(CommandLine("web download /home/u/** ~/**"), copy).isLeft) and
      expect(ScpRule.fromEditor(CommandLine("web upload /tmp/** ~/**"), copy).isLeft)
  }

  test("an exact rule is only for paths without *") {
    expect(ScpRule.exact(RuleAnswer.Allow, request()).exists(_.covers(request()))) and
      expect(ScpRule.exact(RuleAnswer.Allow, request(local = "/home/u/a*b")).isEmpty)
  }

  test("a pattern of a path refuses . and .. parts and other globs") {
    expect(FilePattern.parse("/a/../b").isLeft) and
      expect(FilePattern.parse("~/a/./b").isLeft) and
      expect(FilePattern.parse("/a?").isLeft) and
      expect(FilePattern.parse("/a**").isLeft) and
      expect(FilePattern.parse("a/b").isLeft) and
      expect(FilePattern.parse("/").isRight) and
      expect(pattern("/**").matches("/")) and
      expect(pattern("~/**").matches("~")) and
      expect(!pattern("~/**").matches("/home/u"))
  }

  test("the remote path of an argument of scp") {
    expect(RemotePath.ofArgument("") == RemotePath.parse("~")) and
      expect(RemotePath.ofArgument("a/b/") == RemotePath.parse("~/a/b")) and
      expect(RemotePath.ofArgument("~/a") == RemotePath.parse("~/a")) and
      expect(RemotePath.ofArgument("/") == RemotePath.parse("/")) and
      expect(RemotePath.ofArgument("~root/x").isLeft) and
      expect(RemotePath.ofArgument("a/../b").isLeft) and
      expect(RemotePath.ofArgument("*.log").isLeft) and
      expect(RemotePath.ofArgument("...x").isRight) and
      expect(remote("~").sftp == SftpPath(".")) and
      expect(remote("~/a").sftp == SftpPath("a")) and
      expect(remote("/a").sftp == SftpPath("/a"))
  }

  test("the request of scp's arguments") {
    val cwd = os.Path("/home/u/project")
    val up = ScpRequest.of("dist/app.tar", "web:releases/", ScpRecursion.Single, ScpPreserve.Default, cwd)
    val down = ScpRequest.of("web:/var/log/x.log", ".", ScpRecursion.Single, ScpPreserve.Default, cwd)
    expect(up.map(_.direction) == Right(ScpDirection.Upload)) and
      expect(up.map(_.local) == Right(os.Path("/home/u/project/dist/app.tar"))) and
      expect(up.map(_.remote.unwrap) == Right("~/releases")) and
      expect(down.map(_.direction) == Right(ScpDirection.Download)) and
      expect(down.map(_.local) == Right(cwd)) and
      expect(ScpRequest.of("a", "b", ScpRecursion.Single, ScpPreserve.Default, cwd).isLeft) and
      expect(ScpRequest.of("web:a", "other:b", ScpRecursion.Single, ScpPreserve.Default, cwd).isLeft) and
      expect(ScpRequest.of(".", "web:x", ScpRecursion.Recursive, ScpPreserve.Default, cwd).isLeft) and
      expect(ScpRequest.of("./a:b", "web:x", ScpRecursion.Single, ScpPreserve.Default, cwd).map(_.local) == Right(os.Path("/home/u/project/a:b")))
  }
