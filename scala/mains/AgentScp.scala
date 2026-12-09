// agent-scp and agent-scp-ssh (nix/module/sandbox.nix): copies with scp between the
// sandbox and a host of `--scp`, `--ssh-linux` or `--ssh-macos`, after the user allows
// each copy.
//
// - `agent-scp`: `scp` in the sandbox. It parses the arguments with decline: only `-r`
//   and `-p`, one source and one target, one of them local and the other
//   `<host>:<path>` of a host of the session. Then it runs OpenSSH's scp in the sandbox
//   with SFTP (`-s`) and with agent-scp-ssh as its ssh (`-S`). scp reads and writes the
//   local files in the sandbox: the sandbox decides what it can read and write.
// - `agent-scp-ssh`: scp's ssh in the sandbox. scp gives it ssh's arguments for the
//   host, and it does not use them: it sends the copy (`ScpRequest`, from agent-scp in
//   `AGENT_SANDBOX_SCP_REQUEST`) to its socket in `$AGENT_SANDBOX_SOCKETS`. Outside the
//   sandbox, agent-host-command asks the user, starts the SFTP server of the host, and
//   lets through only the packets of this copy (`SftpFilter`). The agent can change
//   the request or skip agent-scp: agent-host-command checks all of it again.
// See docs/agent-sandbox.md.
package agentsandbox.scp

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import com.monovore.decline.{Command, Opts}
import agentsandbox.lib.*
import agentsandbox.lib.given

/** The settings nix/module/sandbox.nix writes for `agent-scp`.
  *
  * @param scp
  *   OpenSSH's scp.
  * @param ssh
  *   agent-scp-ssh, scp's ssh (`scp -S`).
  */
final case class Config(scp: os.Path, ssh: os.Path) derives upickle.default.Reader

/** The arguments of `scp`.
  *
  * @param source
  *   A local path, or `<host>:<path>`.
  * @param target
  *   A local path, or `<host>:<path>`.
  */
final case class Args(recursion: ScpRecursion, preserve: ScpPreserve, source: CliWord, target: CliWord)

/** `agent-scp`, `scp` in the sandbox. */
object Main:
  val name: CommandName = CommandName("agent-scp")

  val command: Command[Args] =
    Command(
      name.unwrap,
      "Copy a file or a directory between the sandbox and a host of --scp, --ssh-linux or --ssh-macos, after you allow it. One path is local, the other is <host>:<path>."
    )(
      (
        Opts.flag("recursive", "Copy a directory with all that it contains.", short = "r").orFalse.map(ScpRecursion.of),
        Opts
          .flag("preserve", "Keep the times and the mode of the files.", short = "p")
          .orFalse
          .map(if _ then ScpPreserve.Preserve else ScpPreserve.Default),
        Opts.argument[String]("source").map(CliWord(_)),
        Opts.argument[String]("target").map(CliWord(_))
      ).mapN(Args.apply)
    )

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val config = Service.readConfig[Config](file).await
    val cwd = IO(os.pwd).liftToScript.await
    val request = ScpRequest.of(args.source.unwrap, args.target.unwrap, args.recursion, args.preserve, cwd).orFail.await
    val hosts = RemoteSsh.scpFromEnv.liftToScript.await.orFail.await
    failUnless(hosts.contains(request.host))(
      msg"scp: ${request.host} is not a host of scp in this session (the hosts: ${hosts.mkString(", ")}). Start the session with --scp <host>."
    ).await
    val r = if args.recursion.isRecursive then Vector("-r") else Vector.empty
    val p = args.preserve match
      case ScpPreserve.Preserve => Vector("-p")

      case ScpPreserve.Default => Vector.empty
    // `-s`: SFTP, which agent-host-command filters. `--`: the paths are not options.
    val words = Vector(config.scp.toString, "-s", "-S", config.ssh.toString) ++ r ++ p ++
      Vector("--", args.source.unwrap, args.target.unwrap)
    Proc.exec(CommandWords(words), env = Env(Map(SandboxEnvVar.ScpRequest.name -> upickle.default.write(request)))).await
  }

/** `agent-scp-ssh`, scp's ssh in the sandbox. */
object Ssh:
  val name: CommandName = CommandName("agent-scp-ssh")

  val command: Command[CliArgs] =
    Service.argsCommand(name, Help("Connect scp in the sandbox to the SFTP server of a host, through agent-host-command."))

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    // scp's arguments for ssh: agent-host-command uses the host of the request.
    val Configured(file, _) = Service.parse(command, cliArgs).await
    val config = Service.readConfig[HandoffClient](file).await
    val request = IO(sys.env.get(SandboxEnvVar.ScpRequest.name).filter(_.nonEmpty))
      .liftToScript
      .await
      .toRight(msg"${SandboxEnvVar.ScpRequest} is not set: only scp in the sandbox (agent-scp) runs $name.")
      .orFail
      .await
    StreamHandoff
      .connect(
        name,
        config,
        request,
        msg"could not connect to the socket of scp. Only a session with --scp, --ssh-linux or --ssh-macos copies files with scp."
      )
      .await
  }
