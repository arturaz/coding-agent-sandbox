// The program of the coding agents' sandbox, `agent-sandbox` (the build's main for
// it, packages/scala-native.nix). Each script is a subcommand. The Nix module
// (nix/module/) runs them through nix/lib/scripts-command.nix, with their
// settings in `--config`. See docs/agent-sandbox.md.
package agentsandbox.commands

import cats.effect.ExitCode
import cats.syntax.all.*
import agentsandbox.lib.*

object Main extends ScriptApp:
  val commands: Vector[Subcommand] = Vector(
    Subcommand.machine(CommandName("agent-sandbox"), Help("run a coding agent in its sandbox (nix/module/sandbox.nix)"), agentsandbox.sandbox.Main.program, agentsandbox.sandbox.Main.command),
    Subcommand.machine(CommandName("agent-denials"), Help("show the network requests of the coding agents that nono's proxy refused"), agentsandbox.denials.Main.program, agentsandbox.denials.Main.command, agentsandbox.denials.Main.choices),
    Subcommand.machine(CommandName("agent-host-command"), Help("run a command of a coding agent outside its sandbox, if its rule allows it (nix/module/host-commands.nix)"), agentsandbox.host_command.Main.program, agentsandbox.host_command.Main.command),
    Subcommand.machine(CommandName("agent-approve"), Help("ask the user whether a coding agent can reach a domain that is not listed"), agentsandbox.approve.Main.program, agentsandbox.approve.Main.command),
    Subcommand.machine(CommandName("agent-dir-approve"), Help("ask the user whether a coding agent can access a directory outside the project"), agentsandbox.dir_approve.Main.program, agentsandbox.dir_approve.Main.command),
    Subcommand.machine(CommandName("agent-approvals"), Help("show saved approval rules as Nix, or remove rules superseded by Nix"), agentsandbox.approvals.Main.program, agentsandbox.approvals.Main.command),
    Subcommand.machine(CommandName("agent-open-url"), Help("open a login URL of a coding agent in the user's browser"), agentsandbox.open_url.Main.program, agentsandbox.open_url.Main.command),
    Subcommand.withSettings(CommandName("agent-mode"), Help("start a coding agent in one of its modes, and tell when to use each"), agentsandbox.mode.Main.program, agentsandbox.mode.Main.readConfig, agentsandbox.mode.Main.spec),
    Subcommand.withSettings(CommandName("agent-shell"), Help("start a shell in the sandbox view of an agent, without consuming one-shot grants"), agentsandbox.shell.Main.program, agentsandbox.shell.Main.readConfig, agentsandbox.shell.Main.spec),
    Subcommand.machine(CommandName("agent-unsandboxed"), Help("run a coding agent without its sandbox, after the user types CONFIRM"), agentsandbox.unsandboxed.Main.program, agentsandbox.unsandboxed.Main.command),
    Subcommand.withSettings(CommandName("agent-summarize"), Help("ask the coding agents in a set order, or one of them, about a text (nix/module/summarize.nix)"), agentsandbox.summarize.Main.program, agentsandbox.summarize.Main.readConfig, agentsandbox.summarize.Main.spec),
    Subcommand.machine(CommandName("agent-move-settings"), Help("move a coding agent's settings into the home of its sandbox"), agentsandbox.move_settings.Main.program, agentsandbox.move_settings.Main.command),
    Subcommand.machine(CommandName("agent-mcp"), Help("connect a coding agent to a shared sandboxed HTTP MCP server (nix/module/shared-mcp.nix)"), agentsandbox.mcp.Main.program, agentsandbox.mcp.Main.command),
    Subcommand.machine(CommandName("agent-mcp-host"), Help("manage shared sandboxed MCP servers for coding agents (nix/module/shared-mcp.nix)"), agentsandbox.mcp.Host.program, agentsandbox.mcp.Host.command),
    Subcommand.machine(CommandName("agent-git-ssh"), Help("fetch a listed git repository over ssh from a coding agent's sandbox (nix/module/git-ssh.nix)"), agentsandbox.git_ssh.Main.program, agentsandbox.git_ssh.Main.command),
    Subcommand.machine(CommandName("agent-scp"), Help("copy a file between a coding agent's sandbox and a remote host with scp, after the user allows it (nix/module/sandbox.nix)"), agentsandbox.scp.Main.program, agentsandbox.scp.Main.command),
    Subcommand.machine(CommandName("agent-scp-ssh"), Help("connect scp in a coding agent's sandbox to the SFTP server of a host, through agent-host-command (nix/module/sandbox.nix)"), agentsandbox.scp.Ssh.program, agentsandbox.scp.Ssh.command),
    Subcommand.machine(CommandName("agent-worker"), Help("give a prompt to the worker agent of a boss agent's session, from its sandbox (nix/module/workers.nix)"), agentsandbox.worker.Main.program, agentsandbox.worker.Main.command, agentsandbox.worker.Main.effortChoice.choices),
    Subcommand.machine(CommandName("agent-worker-host"), Help("start and watch the runs of a worker agent for its boss, outside the boss's sandbox (nix/module/workers.nix)"), agentsandbox.worker.Host.program, agentsandbox.worker.Host.command),
    Subcommand.machine(CommandName("agent-git-ssh-host"), Help("fetch a listed git repository over ssh for a coding agent, outside its sandbox (nix/module/git-ssh.nix)"), agentsandbox.git_ssh.Host.program, agentsandbox.git_ssh.Host.command)
  )

  val usage: Help =
    Help(
      show"""Usage: agent-sandbox <command> [args...]. The commands of the coding agents (claude, claude-mode, ...) run these.
            |
            |Commands:
            |${Subcommand.lines(commands, commands.map(_.name.unwrap.length).max)}
            |
            |`<command> --help` says more.""".stripMargin
    )

  def program(args: CliArgs): ScriptT[ExitCode] = Subcommand.dispatch(commands, usage, args)
