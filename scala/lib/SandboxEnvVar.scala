// Environment variables that agent-sandbox and its helper commands read or set.
// Kept in one enum so every new variable declares whether a peer MCP daemon
// must unset it (`SandboxEnvVar.clearForPeerDaemon`).
package agentsandbox.lib

import cats.Show

/** An environment variable owned by agent-sandbox and its helper commands. */
enum SandboxEnvVar(val envVar: EnvVar):
  /** Mode flags from agent-mode or agent-shell to agent-sandbox. */
  case Flags extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_FLAGS"))

  /** Outer command prefix from agent-mode to agent-sandbox for session resume. */
  case ResumePrefix extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_RESUME_PREFIX"))

  /** CLI `--ro` and `--rw` directories from agent-mode or agent-shell to agent-sandbox. */
  case ExtraDirs extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_EXTRA_DIRS"))

  /** Verified project root from agent-sandbox to agent-dir-approve. */
  case Project extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_PROJECT"))

  /** Whether the session has open network access, from agent-sandbox to agent-dir-approve. */
  case OpenNetwork extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_OPEN_NETWORK"))

  /** Remote hosts (`--ssh-linux`, `--ssh-macos`, `--scp`) from agent-mode or agent-shell to agent-sandbox and agent-host-command. */
  case Remote extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_REMOTE"))

  /** Session ssh approval rules file from agent-sandbox to agent-host-command. */
  case SshSessionRules extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SSH_SESSION_RULES"))

  /** Session scp approval rules file from agent-sandbox to agent-host-command. */
  case ScpSessionRules extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SCP_SESSION_RULES"))

  /** The hosts of scp after the probes, from agent-sandbox to agent-host-command and to `scp` in the sandbox. */
  case ScpHosts extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SCP_HOSTS"))

  /** One copy, from `scp` in the sandbox (agent-scp) to its ssh (agent-scp-ssh). */
  case ScpRequest extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SCP_REQUEST"))

  /** Host socket directory from agent-mcp-host to a peer MCP daemon sandbox. */
  case DaemonSocketDir extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_DAEMON_SOCKET_DIR"))

  /** Session socket directory inside the sandbox. */
  case Sockets extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SOCKETS"))

  /** Sandbox command name inside the sandbox, for the shell prompt. */
  case Name extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_NAME"))

  /** Mode variant inside the sandbox, for the status line. */
  case Mode extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_MODE"))

  /** Remote ssh host names inside the sandbox, for the ssh wrapper. */
  case SshHosts extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SSH_HOSTS"))

  /** Session ID file inside the sandbox, for the status line. */
  case SessionFile extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_SESSION_FILE"))

  /** The worker of `--worker`, from agent-mode to agent-sandbox. */
  case Worker extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_WORKER"))

  /** The session of a boss agent with a worker, from agent-sandbox to agent-worker-host. */
  case WorkerSession extends SandboxEnvVar(EnvVar("AGENT_SANDBOX_WORKER_SESSION"))

  /** Loopback TCP port inside a shared MCP daemon sandbox. */
  case McpPort extends SandboxEnvVar(EnvVar("AGENT_MCP_PORT"))

  /** Workspace root inside a shared MCP daemon sandbox. */
  case McpWorkspace extends SandboxEnvVar(EnvVar("AGENT_MCP_WORKSPACE"))

  /** The variable name as a string. */
  def name: String = envVar.unwrap

  /** Whether a peer MCP daemon must unset this variable before it starts. */
  def clearForPeerDaemon: Boolean = this match
    case Flags | ResumePrefix | ExtraDirs | Project | OpenNetwork | Remote | SshSessionRules | ScpSessionRules |
        ScpHosts | ScpRequest | Sockets | Name | Mode | SshHosts | SessionFile | Worker | WorkerSession | McpPort |
        McpWorkspace =>
      true

    // DaemonManager sets this explicitly in `env` for the spawned daemon.
    case DaemonSocketDir => false

object SandboxEnvVar:
  given Show[SandboxEnvVar] = Show.show(_.name)

  /** All variables. A worker agent gets none of them (agent-worker-host). */
  val all: Vector[EnvVar] = values.toVector.map(_.envVar)

  /** All variables to unset when spawning a peer MCP daemon. */
  val peerDaemonUnset: Vector[EnvVar] = values.toVector.filter(_.clearForPeerDaemon).map(_.envVar)
