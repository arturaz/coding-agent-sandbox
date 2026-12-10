// agent-sandbox (nix/module/sandbox.nix): runs a coding agent (Claude Code,
// Codex, the Antigravity CLI) in a sandbox, with the given arguments. On Linux, the
// sandbox is bubblewrap with nono inside it (`Backend.Bubblewrap`). On macOS, it is nono
// alone, with Seatbelt (`Backend.Seatbelt`). The sandbox shows the agent only:
// - the system's directories, read-only.
// - the project: the root of the jj or git repository of the current directory (else
//   the current directory), read-write. Its .git/config and .git/hooks stay read-only,
//   because git runs what they say outside the sandbox. So does .vscode, also when it
//   does not exist (`Backend.Bubblewrap.projectFixedDirs`), because VS Code does.
// - its own home (`sandboxHome`) in place of the user's. The agents keep their logins,
//   installs, updates and caches there. Thus a change there has no effect outside.
//   The agent cannot change the files of `fixed` in it (its settings and instructions),
//   which apply to all later sessions. See `FixedFile`.
//   On Linux, the project has its own copy of the directories of `projectState`
//   (transcripts, memory), from `projectStore`. See `ProjectState`. On macOS, the
//   profile of the project refuses the other projects' transcripts and memory
//   (`Main.ownProjectRules`).
// - from the user's real home, only `readOnly` (those that exist).
// - only the environment variables in `keepEnv`, and those in `setEnv`. It does not get
//   D-Bus, the ssh agent or the display, so it cannot start a program outside the
//   sandbox through them.
// - only the network that nono's profile (`nono.profile`) allows. With `network`
//   Listed, only the listed domains. With Open (a mode with `--open`),
//   all of the network. See `Network`.
// - the TCP ports in `forwarding` on the host's loopback (VS Code's port for Claude
//   Code's /ide), and its TCP servers (`tcp`), each on a port of its own loopback. See
//   `Forwarding`.
// - a way to open its login pages in the user's browser (`opener`). See `Opener`.
// - on Linux, no new user namespaces and no input into the terminal (a seccomp filter,
//   `Backend.Bubblewrap.seccomp`).
// - with `hostCommands`, a way to run the commands of a list outside the sandbox (the
//   flag `--system`: systemctl, journalctl, ps, ...). See `HostCommands`.
// - with `--ssh-linux <host>` or `--ssh-macos <host>`, `ssh <host> <command>` with the
//   read-only commands of the host's system. With these flags or `--scp <host>`, copies
//   with scp after a dialog. See `RemoteCommands` and `ScpCopies`.
// - with `clipboard`, the images of the user's clipboard. See `Clipboard`.
// - with `--worker <name>`, `agent-worker`, which gives prompts to a worker agent
//   outside the sandbox. See `WorkerBroker`.
// The agent gets a text that tells it what its mode and flags give it
// (`SessionInstructions`).
// Before the start, it installs the agent or asks whether to update it (`Install`), and
// shows what changed since the last start in the files of `watch` (`Watch`).
// It refuses to run in the home directory or above it, because then the project would
// be all of it. The home mode (`Access.Home`) shows the user's home
// read-only in place of a project. See docs/agent-sandbox.md.
package agentsandbox.sandbox

import cats.effect.{ExitCode, IO, Resource}
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import cats.syntax.all.*
import com.monovore.decline.Command
import agentsandbox.lib.*
import agentsandbox.lib.given

/** An environment variable that the agent gets: a name (`TERM`), or a prefix of names
  * followed by `*` (`LC_*`).
  */
object EnvPattern extends TextNewtype:
  extension (pattern: EnvPattern)
    def matches(name: EnvVar): Boolean =
      val p = pattern.unwrap
      if p.endsWith("*") then name.unwrap.startsWith(p.dropRight(1)) else name.unwrap == p
type EnvPattern = EnvPattern.Type

/** nono (https://github.com/nolabs-ai/nono): its program, and the profile it runs the
  * agent with (the network domains, the files).
  *
  * nono keeps an audit of each session: the requests that its proxy let through and
  * refused (agent-denials shows the refused ones). It writes it into its state
  * directory `state`, which the agent cannot read or write.
  *
  * @param profile
  *   nono's profile (nix/module/network.nix), with the user's home in place of `~`
  *   (`Json.inHome`). nono expands its own `$HOME`, but on Linux nono has a home of
  *   its own (`Main.bubblewrap`).
  * @param profiles
  *   The directory outside the sandbox where agent-sandbox writes `profile` with the
  *   user's home in place of `~` (`Main.profileInHome`).
  * @param state
  *   nono's state directory (`$XDG_STATE_HOME/nono`) outside the sandbox.
  * @param keepDays
  *   Before each start, nono's `audit cleanup` and `session cleanup` remove the sessions
  *   that are older than this. agent-sandbox also removes the profiles in `profiles`
  *   that no start wrote in this time.
  */
final case class Nono(program: os.Path, profile: ujson.Value, profiles: os.Path, state: os.Path, keepDays: Days)
    derives upickle.default.Reader

/** Which network the agent reaches. The profile (nix/module/network.nix) says
  * which domains.
  */
enum Network derives upickle.default.Reader:
  /** Only the domains that nono's profile allows. On Linux, the agent is in a network
    * namespace of nono's own (`isolate`). On macOS, Seatbelt lets it connect only to
    * nono's proxy and to the forwarded ports.
    */
  case Listed

  /** All of the network. nono still runs, so the session has an audit. Its proxy
    * allows all domains. On Linux, the agent is in the host's network, and nono does
    * not limit the other connections (`--sandbox-policy external`), thus programs that
    * do not use the proxy connect directly. nono's Landlock rules cannot let a
    * program listen on a random port (port 0), and its seccomp filter refuses UDP, and
    * with it DNS. On macOS, `--sandbox-policy` does not exist: Seatbelt still lets the
    * agent connect only to the proxy and to the forwarded ports.
    */
  case Open

/** A port on the agent's 127.0.0.1 that connects to `server`.
  *
  * @param server
  *   The server outside the sandbox. For a port of the host's loopback, 127.0.0.1 with
  *   the same port.
  */
final case class Forward(server: SocketAddress[Host], local: Port) derives upickle.default.Reader:
  /** The agent reaches the server itself at `local`: the server is that port of the
    * host's loopback. On macOS, the agent and the host have the same loopback.
    */
  def onLoopback: Boolean = server == SocketAddress(Ipv4Address.fromBytes(127, 0, 0, 1), local)

object Forward:
  def loopback(port: Port): Forward = Forward(SocketAddress(Ipv4Address.fromBytes(127, 0, 0, 1), port), port)

/** What the agent can see of the user's files. */
enum Access derives upickle.default.Reader:
  /** The project. The home of the agents is at the user's home.
    *
    * @param write
    *   Whether the agent changes the project (`files = "project-read-only"` in
    *   modes.nix: read-only). The agents' home and the extra directories do not
    *   depend on it.
    */
  case Project(write: DirAccess)

  /** The user's home, read-only, at its own path (the home mode), and
    * no project. The home of the agents is at its own path (`Config.sandboxHome`), and
    * the agent writes only there. On Linux, bubblewrap hides the paths in
    * `Backend.Bubblewrap.hidden`. On macOS, nono's profile refuses them. The agent
    * must start in the home.
    */
  case Home

  /** The install sandbox (`<agent>-install`): no project and no file of the user. The
    * agent's home is at the user's home (on macOS at its own path), and its `installs`
    * are writable. `Main.installOrUpdate` runs it.
    */
  case Update

/** The ports of the host's loopback and the TCP servers that the agent reaches, each on
  * a port of its own 127.0.0.1. On Linux, see `Backend.Bubblewrap`. On macOS, nono's
  * `--open-port` gives each port, and socat outside the sandbox listens on the host's
  * 127.0.0.1 for each server (`Main.seatbelt`). With `Network.Open` on Linux, the
  * agent connects to the servers directly.
  *
  * @param socat
  *   socat's program.
  * @param shell
  *   A POSIX shell. It starts socat in the background, then runs the next command.
  * @param portVars
  *   The environment variables that hold the ports (VS Code's terminal sets
  *   CLAUDE_CODE_SSE_PORT). A variable that is not set forwards no port.
  * @param tcp
  *   The TCP servers (`tcp` in nix/module/sandbox-settings.nix).
  */
final case class Forwarding(socat: os.Path, shell: os.Path, portVars: Vector[EnvVar], tcp: Vector[Forward])
    derives upickle.default.Reader

/** Opens the agent's login URLs in the user's browser (agent-open-url). The agent
  * sends only the URL. agent-open-url and the browser run outside the sandbox.
  *
  * Outside the sandbox, socat listens on a socket in the session's socket directory
  * (`Main.socketBase`). For each connection, it runs `receiver`, with the URL on its
  * input. socat stops when the sandbox stops (`Main.stopWithParent`). The agent finds
  * the socket in the directory `$AGENT_SANDBOX_SOCKETS`. The agent's `BROWSER` and the
  * first directory in its `PATH` give it `bin/xdg-open` (on macOS, also `bin/open`),
  * which sends its argument to the socket. Without a socket directory, there is no
  * socket, and xdg-open fails.
  *
  * @param receiver
  *   agent-open-url, with the agent's login pages.
  * @param bin
  *   A directory with `xdg-open`, which sends its argument to the socket.
  * @param socket
  *   The socket's name in the socket directory.
  */
final case class Opener(receiver: os.Path, bin: os.Path, socket: os.RelPath) derives upickle.default.Reader

/** Runs the commands of a list outside the sandbox, for the agent (agent-host-command):
  * with `<agent>-mode --system`, systemctl, journalctl, ps and the others that only show the
  * system. It works as `Opener` does: socat listens on a socket and runs `receiver` for
  * each connection. `bin`, first in the agent's `PATH`, has a command for each name of
  * the list, which sends its arguments to the socket and shows the answer.
  *
  * @param receiver
  *   agent-host-command, with the list of commands.
  * @param bin
  *   A directory with the commands that send their arguments to the socket.
  * @param socket
  *   The socket's name in the socket directory.
  * @param answerWait
  *   How long socat waits for agent-host-command's answer: longer than its timeout.
  */
final case class HostCommands(receiver: os.Path, bin: os.Path, socket: os.RelPath, answerWait: Seconds)
    derives upickle.default.Reader

/** The copies with scp to and from the hosts of `--scp`, `--ssh-linux` and
  * `--ssh-macos`, after a dialog (agent-host-command with `scp`). socat listens on
  * `socket` and runs `receiver` for each copy, with the connection as its input and
  * output: the request, then SFTP's packets. `bin`, first in the agent's `PATH`, has
  * `scp` (agent-scp).
  *
  * @param receiver
  *   agent-host-command, with the rules of scp.
  * @param bin
  *   A directory with `scp`.
  * @param socket
  *   The socket's name in the socket directory.
  * @param answerWait
  *   How long socat waits for the rest of the data after one side ended.
  */
final case class ScpCopies(receiver: os.Path, bin: os.Path, socket: os.RelPath, answerWait: Seconds)
    derives upickle.default.Reader

/** Runs `ssh <host> <command>` for the agent on the hosts of `--ssh-linux` and
  * `--ssh-macos` (`RemoteSsh.fromEnv`, from agent-mode or agent-shell): the
  * read-only commands of the host's system, and others after a dialog
  * (agent-host-command with `remote`), and copies with scp (`scp`). Without such
  * hosts, the sandbox does not use it. Before the start, agent-sandbox checks each
  * host with `RemoteSsh.probe` and `RemoteSsh.runSftpProbe`. It works as
  * `HostCommands` does, with a socket of its own. `bin`, first in the agent's `PATH`,
  * has `ssh`, which sends a command for one of the hosts to the socket.
  *
  * @param receiver
  *   agent-host-command, with the rules of the remote hosts.
  * @param bin
  *   A directory with `ssh` (`remoteSsh` in nix/module/sandbox.nix).
  * @param socket
  *   The socket's name in the socket directory.
  * @param answerWait
  *   How long socat waits for the answer: longer than the command and the dialog.
  * @param ssh
  *   ssh's program, for the probe.
  * @param probeTimeout
  *   How long the probe of a host can run.
  */
final case class RemoteCommands(
    receiver: os.Path,
    bin: os.Path,
    socket: os.RelPath,
    answerWait: Seconds,
    ssh: os.Path,
    probeTimeout: Seconds,
    scp: ScpCopies
) derives upickle.default.Reader

/** The remote hosts of a session after the probes.
  *
  * @param scpHosts
  *   The hosts of `--scp`, and the hosts of `--ssh-linux` and `--ssh-macos` that have
  *   SFTP.
  */
final case class RemoteStart(commands: RemoteCommands, scpHosts: Vector[SshDestination])

/** Gives the agent the images of the user's clipboard
  * (`programs.agent-sandbox.clipboardImages`), for example a screenshot to paste into
  * Claude Code. It works as `Opener` does: socat listens on a socket and runs
  * `receiver` for each connection. `bin`, first in the agent's `PATH`, has the command
  * with which Claude Code reads an image (on Linux `wl-paste`, on macOS `osascript`).
  * It sends its request to the socket. `receiver` gives only images, never the text of
  * the clipboard.
  *
  * @param receiver
  *   agent-clipboard-images (nix/module/outside/clipboard-images-linux.sh or
  *   clipboard-images-macos.sh).
  * @param bin
  *   A directory with the command that sends its request to the socket.
  * @param socket
  *   The socket's name in the socket directory.
  * @param answerWait
  *   How long socat waits for the image.
  */
final case class Clipboard(receiver: os.Path, bin: os.Path, socket: os.RelPath, answerWait: Seconds)
    derives upickle.default.Reader

/** Asks the user about a request to a domain that is not listed (agent-approve), in
  * place of a refusal. nono's proxy holds the request, and asks through its approval
  * webhook (`network.approval_backends` in nono's profile, `Main.withApproval`).
  *
  * Outside the sandbox, socat listens on a socket in a directory of the session that
  * the agent cannot write (`Main.approvalDir`). For each request, it runs `receiver`,
  * with nono's HTTP request on its input. On Linux, nono runs in bubblewrap, thus
  * bubblewrap shows the directory read-only at `Main.approvalMount`. There, the agent
  * can connect to the socket too: it can show a dialog, but its answer grants
  * nothing. On macOS, Seatbelt does not let the agent connect to it.
  *
  * @param receiver
  *   agent-approve, with the dialog.
  * @param socket
  *   The socket's name in the directory.
  * @param timeout
  *   How long nono waits for the answer (`timeout_secs`), longer than the dialog.
  *   Then it refuses the request.
  */
final case class Approval(receiver: os.Path, socket: os.RelPath, timeout: Seconds) derives upickle.default.Reader

/** What makes the sandbox: it differs for each system. */
enum Backend derives upickle.default.Reader:
  /** Linux: bubblewrap, with nono inside it. bubblewrap shows the agent only the
    * paths of the sandbox, puts its home at the user's home, and gives it PID and IPC
    * namespaces of its own. nono runs inside it, and the agent runs inside nono.
    *
    * With `network` Listed, nono puts the agent in a network namespace of its own.
    * There, 127.0.0.1 is the loopback of the namespace, not the host's. Thus the agent
    * cannot reach a server on the host's loopback, for example VS Code's server for
    * Claude Code's /ide. nono cannot open one port of the host into its namespace (it
    * refuses `open_port` with `isolate`). A Unix socket goes through the namespace,
    * because its address is a file. Thus two socat programs forward each `Forward` of
    * `Forwarding`:
    *   - Outside nono, in the host's network: from the socket
    *     `<socketDir>/<local>.sock` to the server.
    *   - Inside nono, in the agent's network: from 127.0.0.1:<local> to that socket.
    *
    * The agent then reaches only these ports of the host and these servers, and
    * nothing else of the host's network. With Open, the agent is in the host's network
    * and reaches them without this.
    *
    * @param bwrap
    *   bubblewrap's program.
    * @param setpriv
    *   util-linux's setpriv. It stops the sockets' socat programs when the sandbox
    *   stops.
    * @param seccomp
    *   It runs its arguments with a seccomp filter (nix/module/inside/seccomp.py): no user
    *   namespaces, and no input into the terminal. It runs in nono, after nono made
    *   its own user namespace, just before the agent.
    * @param system
    *   The system's directories that the sandbox shows, read-only: those of all Linux
    *   systems. One that this system does not have is an empty directory in the
    *   sandbox, because nono refuses a profile with a missing path (`Main.systemDirs`).
    * @param projectReadOnly
    *   The paths in the project that stay read-only.
    * @param projectFixedDirs
    *   The directories in the project that stay read-only, also when they do not
    *   exist: the sandbox makes them first (`Main.makeProjectDirs`).
    * @param removeEmptyDirs
    *   It waits for the signal of `Main.stopWithParent`, then removes each of its
    *   arguments that is an empty directory: those that the sandbox made.
    * @param projectStore
    *   The directory with a directory for each project, outside the agents' home, with
    *   the project's copies of `projectState`.
    * @param socketDir
    *   An empty directory in the sandbox for the sockets: the forwarded ports', and
    *   the session's socket directory's. nono's profile lets the agent connect to the
    *   sockets in it.
    * @param hidden
    *   The paths that the sandbox shows empty: a directory as an empty directory, a
    *   file as /dev/null: with `Access.Home`, the credentials of the user's home. Also
    *   the Nix daemon's socket, except in a mode with `nix` (modes.nix).
    */
  case Bubblewrap(
      bwrap: os.Path,
      setpriv: os.Path,
      seccomp: os.Path,
      system: Vector[os.Path],
      projectReadOnly: Vector[os.RelPath],
      projectFixedDirs: Vector[os.RelPath],
      removeEmptyDirs: os.Path,
      projectStore: os.Path,
      projectState: Vector[ProjectState],
      socketDir: os.Path,
      hidden: Vector[os.Path]
  )

  /** macOS: nono alone, with Seatbelt. Seatbelt cannot show a path at another path,
    * thus the agent's HOME is `sandboxHome`, at its own path. In it, a link for each of
    * `readOnly` goes to the path in the user's home (`Main.linkReadOnly`). nono's
    * profile (network.nix) keeps the project's .git/config and .git/hooks read-only. The
    * agent has no PID namespace, but Seatbelt lets it signal and see only the processes
    * of its sandbox.
    *
    * Java programs do not use HTTPS_PROXY, and their connection to the proxy at
    * 127.0.0.1 goes through an IPv6 socket (to ::ffff:127.0.0.1), which Seatbelt
    * refuses. Seatbelt lets the agent connect to the proxy's port at ::1. Thus nono's
    * proxy gets a port that agent-sandbox selects (`--proxy-port`), and socat outside
    * the sandbox forwards that port from ::1 to 127.0.0.1. `Config.javaNetwork` then
    * gives the Java programs the proxy at ::1.
    *
    * @param env
    *   env(1). It starts nono with only the agent's environment.
    * @param tmp
    *   The agent's TMPDIR, in `sandboxHome`. nono's profile does not let the agent write
    *   to /tmp or the user's TMPDIR, which other programs of the user use.
    * @param socketDirs
    *   The directories in `sandboxHome` in which nono's profile lets the agent's
    *   programs make Unix sockets. nono ignores a directory that does not exist, thus
    *   `Main.seatbelt` makes them first.
    * @param projectState
    *   The directories of the agents' home of which each project has its own entry.
    *   Seatbelt cannot show a project's copy at their path, thus all projects share
    *   them. In those with `MoveIn.PathName`, the profile of a project refuses the
    *   other projects' entries (`Main.ownProjectRules`).
    */
  case Seatbelt(
      env: os.Path,
      tmp: os.Path,
      socketDirs: Vector[os.Path],
      projectState: Vector[ProjectState]
  )

/** A file in the agents' home that the agent reads but cannot change (the agent's
  * `fixedFiles` in nix/module/default.nix). Before the start, `Main.makeFixed` makes it
  * when it does not exist. On Linux, bubblewrap shows it read-only
  * (`Main.fixedMounts`). On macOS, nono's profile refuses changes to it
  * (nix/module/network.nix).
  *
  * @param path
  *   The path relative to the agents' home.
  * @param initial
  *   The file in the Nix store with the text of a new file.
  */
final case class FixedFile(path: os.RelPath, initial: os.Path) derives upickle.default.Reader

/** What moves into a project's copy of a `ProjectState` directory, from the shared
  * one, when the sandbox makes it.
  */
enum MoveIn derives upickle.default.Reader:
  case Nothing

  /** The entry with the project's path as its name, with `-` for each character that
    * is not a letter or a digit (Claude Code's names, `Main.pathName`).
    */
  case PathName

/** A directory of the agents' home of which each project has its own copy (the
  * agent's `projectState` in nix/module/default.nix). On Linux, bubblewrap mounts the
  * project's copy over it (`Main.projectStateMounts`).
  *
  * @param path
  *   The path relative to the agents' home.
  */
final case class ProjectState(path: os.RelPath, moveIn: MoveIn) derives upickle.default.Reader

/** A rule of Seatbelt's profile language (SBPL), for nono's
  * `unsafe_macos_seatbelt_rules`. nono puts these after its own rules, and the last
  * rule that matches decides.
  */
object SeatbeltRule extends TextNewtype
type SeatbeltRule = SeatbeltRule.Type

/** The approval webhook in nono's profile (`Main.withApproval`).
  *
  * @param socket
  *   agent-approve's socket, at the path where nono sees it.
  */
final case class NonoApproval(socket: os.Path, timeout: Seconds)

/** A JSON file in the agents' home, and the values in it that `Watch` watches.
  *
  * @param path
  *   The path relative to the agents' home.
  * @param keys
  *   For each value, its keys, outermost first. `*` stands for each field of an
  *   object (`Json.leavesAt`).
  */
final case class WatchedJson(path: os.RelPath, keys: Vector[Vector[JsonKey]]) derives upickle.default.Reader

/** A relative path pattern in `Watch.trees`. A `*` segment matches one directory or
  * file name.
  */
object WatchedPathPattern extends TextNewtype:
  extension (pattern: WatchedPathPattern)
    def matches(path: os.RelPath): Boolean =
      val parts = pattern.unwrap.split('/').toVector
      parts.length == path.segments.length &&
        parts.zip(path.segments).forall((p, s) => p == "*" || p == s)
type WatchedPathPattern = WatchedPathPattern.Type

/** A JSON file pattern in `Watch.trees`, and the key paths in it that `Watch` skips.
  *
  * @param path
  *   The path pattern relative to the agents' home.
  * @param keys
  *   For each skipped value, its keys, outermost first. `*` stands for each field of
  *   an object or each item of an array (`Json.without`).
  */
final case class WatchedJsonIgnore(path: WatchedPathPattern, keys: Vector[Vector[JsonKey]])
    derives upickle.default.Reader

/** What the sandbox compares with the last start, before it starts the agent (the
  * agent's `watched` in nix/module/default.nix): the files in the agents' home that
  * all sessions of all projects use, which the agent can change (MCP servers, skills).
  * See `Main.checkWatched`.
  *
  * @param stamp
  *   The state at the last start, outside the agents' home.
  * @param trees
  *   Files and directories, relative to the agents' home. For each file in them, the
  *   sandbox compares its SHA-256.
  * @param ignore
  *   Files in `trees` that the sandbox skips.
  * @param ignoreJson
  *   JSON files in `trees` whose non-ignored JSON leaves the sandbox compares instead
  *   of their SHA-256.
  * @param summarized
  *   Directories in `trees` that the report of the changes shows in short.
  * @param sha256sum
  *   coreutils' sha256sum.
  * @param trustedLinks
  *   A directory outside the agents' home, with the same paths as the agents' home
  *   (Home Manager's files of the current generation). A link at `<file>` whose file
  *   in the Nix store is the file of `<trustedLinks>/<file>` points to
  *   `<trustedLinks>/<file>` in the state. Thus a new generation is not a change. None:
  *   the state has each link's own target.
  */
final case class Watch(
    stamp: os.Path,
    json: Vector[WatchedJson],
    trees: Vector[os.RelPath],
    ignore: Vector[WatchedPathPattern],
    ignoreJson: Vector[WatchedJsonIgnore],
    summarized: Vector[Summarized],
    sha256sum: os.Path,
    trustedLinks: Option[os.Path],
    review: Review
) derives upickle.default.Reader

/** The jj repository of the states of `Watch` that the user accepted, for a review of
  * the changes (`d` before the start). `repo/home` has a copy of the files of
  * `Watch.trees`, and `repo/values.txt` the values of `Watch.json`. `@-` is the state at
  * the last start that the user accepted, `@` the state now. The SHA-256 of the stamp
  * still finds the changes: the repository only shows them.
  *
  * @param repo
  *   The repository, outside the agents' home.
  * @param jjConfig
  *   The only configuration of jj that the review reads (`JJ_CONFIG`), not the user's.
  * @param coreutils
  *   The directory of coreutils' programs (`cp`, `rm`).
  * @param command
  *   The command that shows the changes, in `repo`, with jj first on its PATH.
  */
final case class Review(repo: os.Path, jj: os.Path, jjConfig: os.Path, coreutils: os.Path, command: CommandWords)
    derives upickle.default.Reader

/** What the user answers before the start, when watched files changed. */
enum StartChoice:
  case Start, Stop, ShowChanges

/** A directory of `Watch.trees` that the agent's own program changes frequently. The
  * report of the changes shows `about` once, and then for each file only whether it
  * changed, is new or went away, and its path in the directory.
  *
  * @param path
  *   The path relative to the agents' home.
  * @param about
  *   What writes into the directory, and the risk when an agent changes it.
  */
final case class Summarized(path: os.RelPath, about: Message) derives upickle.default.Reader

/** A line of the state of `Watch` (`Main.watchedLines`): `<file>: <path> = <value>`
  * for a value of a JSON file, `<file>: sha256 <hash>` for a file of `Watch.trees`,
  * `<file> -> <target>` for a link.
  */
object WatchedLine extends TextNewtype:
  extension (line: WatchedLine)
    /** Whether the line is about a file in `dir`. */
    def isIn(dir: os.RelPath): Boolean = line.unwrap.startsWith(show"$dir/")

    /** What the line is about. A line with `: sha256 ` is about the content of a file.
      * Else a line with ` -> ` is about a link.
      */
    def kind: WatchedKind =
      if line.unwrap.contains(": sha256 ") then WatchedKind.Content
      else if line.unwrap.contains(" -> ") then WatchedKind.Link
      else WatchedKind.Value

    /** The file that the line is about. The last `: sha256 ` ends the name of a file
      * with a hash (a hash has no `:`). Else the first ` -> ` ends the name of a link.
      */
    def file: os.RelPath =
      val text = line.unwrap
      os.RelPath(line.kind match
        case WatchedKind.Content => text.take(text.lastIndexOf(": sha256 "))
        case WatchedKind.Link    => text.take(text.indexOf(" -> "))
        case WatchedKind.Value   => text.takeWhile(_ != ':'))

    /** What the line says about its file: `sha256 <hash>`, the target of a link, or
      * `<path> = <value>`.
      */
    def detail: PathText =
      val text = line.unwrap
      PathText(line.kind match
        case WatchedKind.Content => text.drop(text.lastIndexOf(": sha256 ") + 2)
        case WatchedKind.Link    => text.drop(text.indexOf(" -> ") + 4)
        case WatchedKind.Value   => text.dropWhile(_ != ':').drop(2))
type WatchedLine = WatchedLine.Type

/** What a `WatchedLine` is about. */
enum WatchedKind:
  /** The SHA-256 of a file. */
  case Content

  /** The target of a link. */
  case Link

  /** A value of a JSON file. */
  case Value

/** How the sandbox installs and updates the agent (the agent's `install` in
  * nix/module/default.nix).
  *
  * @param sandbox
  *   The install sandbox (`Access.Update`), with the arguments `install [<version>]` or
  *   `versions` (the installed version on one line, then the latest version).
  * @param installed
  *   The agent's program in the agents' home, relative to it. When it does not exist,
  *   the sandbox installs the agent.
  * @param versions
  *   Whether `sandbox` has `versions`. Else the sandbox does not look for updates.
  * @param stamp
  *   A file outside the agents' home. Its time is the time of the last look for an
  *   update.
  */
final case class Install(sandbox: os.Path, installed: os.RelPath, versions: Boolean, stamp: os.Path)
    derives upickle.default.Reader

/** The shared sandboxed MCP servers that the agent can connect to (`agent-mcp`).
  *
  * @param receiver
  *   `agent-mcp-host`, outside the sandbox.
  * @param bin
  *   The directory with `agent-mcp`, first on PATH in the sandbox.
  * @param socket
  *   The socket in `$AGENT_SANDBOX_SOCKETS` that `agent-mcp` connects to.
  */
final case class SharedMcp(receiver: os.Path, bin: os.Path, socket: os.RelPath) derives upickle.default.Reader

/** Lets git in the sandbox fetch the repositories of
  * `programs.agent-sandbox.gitReadOnlyRepos` over ssh (nix/module/git-ssh.nix). It works
  * as `SharedMcp` does: socat listens on a socket and runs `receiver` for each
  * connection. git's `GIT_SSH_COMMAND` (`agent-git-ssh`, in `setEnv`) sends its request
  * to the socket.
  *
  * @param receiver
  *   agent-git-ssh-host, which runs ssh with only git-upload-pack of a listed repository.
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param answerWait
  *   How long socat waits for the rest of the data from the server after git closed its
  *   input.
  */
final case class GitSsh(receiver: os.Path, socket: os.RelPath, answerWait: Seconds) derives upickle.default.Reader

/** Runs the worker agent of `--worker <name>` for the agent (agent-worker-host,
  * nix/module/workers.nix). It works as `HostCommands` does: socat listens on a socket
  * and runs `receiver` for each connection. `bin`, first in the agent's `PATH`, has
  * `agent-worker`, which sends a request to the socket. Without `--worker`, the
  * sandbox does not use it.
  *
  * @param receiver
  *   agent-worker-host, with the workers of the settings.
  * @param bin
  *   A directory with `agent-worker`.
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param answerWait
  *   How long socat waits for an answer: longer than one wait of agent-worker-host.
  * @param workers
  *   The workers that `--worker` can give.
  */
final case class WorkerBroker(
    receiver: os.Path,
    bin: os.Path,
    socket: os.RelPath,
    answerWait: Seconds,
    workers: Vector[WorkerName]
) derives upickle.default.Reader

/** The worker of a session after the checks.
  *
  * @param session
  *   What agent-worker-host gets: the worker, the session and the project.
  */
final case class WorkerStart(broker: WorkerBroker, session: WorkerSession)

/** Asks the user about access to a directory outside the project (agent-dir-approve).
  *
  * @param receiver
  *   agent-dir-approve, with the dialog.
  * @param bin
  *   A directory with `agent-request-dir`, first on PATH in the sandbox.
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param answerWait
  *   How long socat waits for the answer.
  */
final case class DirApproval(receiver: os.Path, bin: os.Path, socket: os.RelPath, answerWait: Seconds)
    derives upickle.default.Reader

/** Extra directory rules and protected boundaries for `Access.Project` sessions.
  *
  * @param rules
  *   Directory rules from Nix settings (`approvals.dirs.rules`).
  * @param saved
  *   The file with permanent directory rules from dialog answers.
  * @param onceDir
  *   The directory with per-project one-shot grants (`allow-once`).
  * @param onceConsumption
  *   Whether to consume `onceDir` on start (`Consume` for agents, `Keep` for `agent-shell`).
  * @param homeHidden
  *   Hidden credential and history paths in the user's home.
  * @param protectedDirs
  *   Sandbox internal directories that must never be exposed.
  */
final case class DirAccessConfig(
    rules: Vector[DirRule],
    saved: os.Path,
    onceDir: os.Path,
    onceConsumption: OnceConsumption,
    homeHidden: Vector[os.Path],
    protectedDirs: Vector[os.Path]
) derives upickle.default.Reader

/** The settings nix/module/sandbox.nix writes. */
final case class Config(
    /** The command of the sandbox (`claude`, `agent-shell-claude`). nono's audit has it as the
      * name of the session.
      */
    name: CommandName,
    /** The agent's command. It runs inside the sandbox. */
    program: os.Path,
    sandboxHome: os.Path,
    readOnly: Vector[os.Path],
    fixed: Vector[FixedFile],
    /** The directories in the agents' home that stay read-only: the installs of the
      * agents. Empty in the install sandbox.
      */
    installs: Vector[os.RelPath],
    /** None: the sandbox does not install the agent (`agent-shell`, the install
      * sandbox).
      */
    install: Option[Install],
    /** None: the sandbox compares nothing (`agent-shell`, the install sandbox). */
    watch: Option[Watch],
    keepEnv: Vector[EnvPattern],
    setEnv: Env,
    access: Access,
    network: Network,
    nono: Nono,
    forwarding: Forwarding,
    opener: Opener,
    /** None: the agent runs no command outside the sandbox. */
    hostCommands: Option[HostCommands],
    /** None: the mode takes no `--ssh-linux`, `--ssh-macos` and `--scp` (the home mode,
      * a mode with only the agent's API).
      */
    remoteCommands: Option[RemoteCommands],
    /** None: the agent does not get the images of the clipboard. */
    clipboard: Option[Clipboard],
    /** None: a request to a domain that is not listed fails (403) without a question. */
    approval: Option[Approval],
    /** None: directory access approvals are off or not available in this mode. */
    dirApproval: Option[DirApproval],
    /** None: extra directory access is not available in this mode (`home`, `update`, daemon). */
    dirAccess: Option[DirAccessConfig],
    /** Some: this sandbox runs a shared MCP daemon and exposes its socket in the
      * directory from `AGENT_SANDBOX_DAEMON_SOCKET_DIR`.
      */
    daemonSocket: Option[os.RelPath],
    /** None: no shared MCP servers are configured or available in this mode. */
    sharedMcp: Option[SharedMcp],
    /** None: git fetches no repository over ssh (no `gitReadOnlyRepos`, or no `nix`). */
    gitSsh: Option[GitSsh],
    /** None: the mode takes no `--worker` (no workers, the home mode, a read-only
      * project, only the agent's API, or the sandbox of a worker itself).
      */
    worker: Option[WorkerBroker],
    /** Runs in the sandbox before the agent, and gives the Java programs the agent's
      * home and nono's proxy (nix/module/inside/java-network.sh).
      */
    javaNetwork: os.Path,
    /** None: do not print a resume command after exit. */
    resume: Option[ResumeSpec],
    /** None: the agent does not get a text with what its mode gives it (an agent without
      * `sessionInstructions`, the install sandbox, a shared MCP server).
      */
    instructions: Option[SessionInstructions],
    backend: Backend
) derives upickle.default.Reader

/** What each backend needs to start the agent.
  *
  * @param project
  *   The directory that the agent can write. None with `Access.Home`.
  * @param extraDirs
  *   Verified extra directories mounted outside the project.
  * @param extraHidden
  *   Hidden or denied paths inside `extraDirs` that stay hidden.
  * @param forwarded
  *   The ports of the host's loopback and the servers that the agent reaches, each on
  *   a port of its own loopback (`Forwarding`).
  * @param socketDir
  *   The session's directory outside the sandbox with the sockets of `Opener`,
  *   `HostCommands` and `Clipboard`. None: there is no socket.
  * @param approvalSocket
  *   agent-approve's socket outside the sandbox (`Approval`), in a directory of its
  *   own. None: no approval.
  * @param env
  *   The agent's environment.
  * @param profile
  *   nono's profile with the user's home in it (`Main.profileInHome`), outside the
  *   sandbox.
  * @param program
  *   The words that start the agent, with its commands (`Main.withCommands`) and
  *   arguments.
  */
final case class Session(
    config: Config,
    cwd: os.Path,
    home: os.Path,
    project: Option[os.Path],
    extraDirs: Vector[VerifiedExtraDir],
    extraHidden: Vector[os.Path],
    forwarded: Vector[Forward],
    socketDir: Option[os.Path],
    daemonSocketDir: Option[os.Path],
    daemonPort: Option[Port],
    approvalSocket: Option[os.Path],
    env: Env,
    profile: os.Path,
    program: Vector[CliWord],
    /** The directory of the agent's instructions for this session
      * (`SessionInstructions.dir`). None: the agent gets none.
      */
    instructionsDir: Option[SessionDir]
)

/** Verified extra directories and hidden subpaths resolved for a session start. */
final case class ResolvedExtraDirs(
    dirs: Vector[VerifiedExtraDir],
    hidden: Vector[os.Path],
    onceFile: Option[os.Path]
)

/** The settings that nix/module/sandbox.nix writes: the settings of a mode (`Config`),
  * in parts for the flags that it takes.
  *
  * @param name
  *   The command of the mode without flags (`claude`, `claude-home`).
  * @param command
  *   The command of the agent (`claude`, `agent-shell-claude`), for the names of the
  *   variants (`ModeVariant.command`).
  * @param flags
  *   The flags of the mode. None: the sandbox takes no flags (the install sandbox, the
  *   sandbox of a shared MCP server).
  */
final case class SandboxSettings(name: CommandName, command: CommandName, flags: Option[ModeFlags], settings: SettingsParts)
    derives upickle.default.Reader

/** The sandbox of this start: the settings of the variant of the mode with the flags of
  * `AGENT_SANDBOX_FLAGS` (agent-mode gives them).
  *
  * @param profileName
  *   The name of nono's profile of the session (`Main.profileFile`).
  */
/** @param variant
  *   The mode and the flags of the session. None: the sandbox takes no flags (the install
  *   sandbox, a shared MCP server).
  */
final case class Started(config: Config, profileName: os.RelPath, variant: Option[ModeVariant])

object Started:

  /** The sandbox with the settings in `file`. */
  def read(file: os.Path): ScriptT[Started] = async[ScriptT] {
    val wanted = ModeFlagsEnv.take.await
    val settings = Service.readUserConfig[SandboxSettings](file).await
    val variant = settings.flags match
      case None =>
        failUnless(wanted.isEmpty)(msg"${settings.name} takes no flags.").await
        None

      case Some(f) => Some(f.variant(wanted).orFail.await)
    val name = variant.fold(settings.name)(_.command(settings.name, settings.command))
    val json = settings.settings.settingsOf(variant.fold(Vector.empty)(_.values)).orFail.await
    val env = Vector(SandboxEnvVar.Name.name -> ujson.Str(name.unwrap)) ++
      variant.map(v => SandboxEnvVar.Mode.name -> ujson.Str(v.name.unwrap))
    val own = ujson.Obj("name" -> ujson.Str(name.unwrap), "setEnv" -> ujson.Obj.from(env))
    val merged = Json.merge(json, own, JsonPath("")).orFail.await
    val config = Either
      .catchNonFatal(upickle.default.read[Config](merged))
      .leftMap(e => msg"could not read the settings in $file: ${e.getMessage}.")
      .orFail
      .await
    Started(
      config,
      os.RelPath(variant.fold(file.last)(v => show"${file.last.stripSuffix(".json")}-${v.name}.json")),
      variant
    )
  }

object Main:
  val name: CommandName = CommandName("agent-sandbox")

  val command: Command[CliArgs] =
    Service.argsCommand(name, Help("Run a coding agent in a sandbox, with only the project and its own home."))

  /** bwrap's arguments that mount each of `paths` that exists at the same path. */
  def mounts(option: CliWord, paths: Seq[os.Path]): IO[Vector[CliWord]] =
    Files.existing(paths).map(_.flatMap(p => Vector(option, CliWord(p.toString), CliWord(p.toString))))

  /** Linux: fails with what to do when AppArmor does not let `bwrap` make the sandbox's
    * namespaces. Ubuntu (23.10 and later) lets only a program with an AppArmor profile
    * make a user namespace. Ubuntu 24.04 loads none for /usr/bin/bwrap. A bwrap from the
    * Nix store has none. Thus the check runs `bwrap` and does not look at its path. Without this, bwrap says only "setting
    * up uid map: Permission denied".
    */
  def checkAppArmor(bwrap: os.Path): ScriptT[Unit] = async[ScriptT] {
    val setting = os.root / "proc" / "sys" / "kernel" / "apparmor_restrict_unprivileged_userns"
    val restricted = Files.readIfExists(setting).liftToScript.await.exists(_.trim == "1")
    if restricted then
      // The smallest sandbox: bwrap makes a user namespace and runs `true` in it.
      val proc = os.proc(bwrap, "--ro-bind", "/", "/", "true")
      val (status, out) = Proc.output(proc, os.root, stderr = Stderr.IntoOutput).liftToScript.await
      val fix =
        if bwrap.startsWith(os.root / "nix" / "store") then
          "Install the system's bubblewrap (on Ubuntu: sudo apt install bubblewrap), give it an AppArmor " +
            "profile, set programs.agent-sandbox.linux.bwrap = \"/usr/bin/bwrap\", and switch again."
        else show"Give $bwrap an AppArmor profile that does not confine it."
      failUnless(status.isSuccess)(
        msg"AppArmor lets only programs with a profile make the sandbox ($setting is 1), and $bwrap cannot make it: $out. " +
          fix + " See docs/linux.md."
      ).await
  }

  /** bwrap's arguments that show each of `paths` read-only at the same path, and an
    * empty directory for each that does not exist (see `Backend.Bubblewrap.system`).
    */
  def systemDirs(paths: Vector[os.Path]): IO[Vector[CliWord]] =
    IO.blocking(paths.flatMap(p => if os.exists(p) then CliWord.of("--ro-bind", p, p) else CliWord.of("--dir", p)))

  /** The environment variables that `keep` matches, with their values, and those in
    * `set`.
    */
  def environment(keep: Vector[EnvPattern], set: Env): IO[Env] =
    IO(sys.env).map(env => Env(env.filter((n, _) => keep.exists(_.matches(EnvVar(n)))) ++ set.unwrap))

  /** The ports in the environment variables `vars`. A variable that is not set gives
    * none.
    */
  def ports(vars: Vector[EnvVar]): ScriptT[Vector[Port]] =
    IO(sys.env).liftToScript.flatMap(env =>
      vars.flatTraverse(name =>
        env.get(name.unwrap).filter(_.nonEmpty).toVector.traverse(text =>
          Port.fromString(text).toRight(msg"$name is '$text', which is not a TCP port.").orFail
        )
      )
    )

  /** The words that start `command` in the background with `shell`, and then run
    * `next`. With `socket`, they first wait until `command` makes that socket, but at
    * most 2 seconds. bwrap can show the socket only after it exists, and the agent can
    * connect only after it exists.
    */
  def inBackground(shell: os.Path, command: Vector[CliWord], next: Vector[CliWord], socket: Option[os.Path] = None): Vector[CliWord] =
    val start = (1 to command.size).map(i => show""""$${$i}"""").mkString(" ")
    // 200 × 10 ms. `$0` is the socket.
    val waitForSocket = socket.fold("")(_ => """i=0; while [ ! -S "$0" ] && [ $i -lt 200 ]; do sleep 0.01; i=$((i + 1)); done; """)
    Vector(
      CliWord(shell.toString),
      CliWord("-c"),
      // `exec`: the shell does not stay between the agent and its terminal.
      CliWord(show"""$start & shift ${command.size}; $waitForSocket""" + """exec "$@""""),
      CliWord(socket.fold("in-background")(_.toString))
    ) ++ command ++ next

  /** The words that start socat in the background, which forwards each connection
    * from its address `from` to its address `to`, and then run `next`. socat writes no
    * log, because its messages would go into the agent's terminal.
    */
  def forward(forwarding: Forwarding, from: CliWord, to: CliWord, next: Vector[CliWord]): Vector[CliWord] =
    inBackground(forwarding.shell, Vector(CliWord(forwarding.socat.toString), CliWord("-lf"), CliWord("/dev/null"), from, to), next)

  /** The words that run `command`, and stop it when its parent process stops. The
    * parent is the process that `inBackground` starts it from, which becomes the
    * sandbox. On Linux, setpriv asks the kernel for a signal. On macOS, there is no
    * such signal, thus a shell looks for the parent each second.
    */
  def stopWithParent(config: Config, command: Vector[CliWord]): Vector[CliWord] =
    config.backend match
      case b: Backend.Bubblewrap => CliWord.of(b.setpriv, "--pdeathsig", "TERM") ++ command

      case _: Backend.Seatbelt =>
        CliWord.of(
          config.forwarding.shell,
          "-c",
          """"$@" & child=$!; while kill -0 "$PPID" 2>/dev/null; do sleep 1; done; kill "$child"""",
          "stop-with-parent"
        ) ++ command

  /** The words that run `next` with the opener's `xdg-open` as its `BROWSER` (see
    * `Opener`), and with `bins` first in its `PATH` (the opener's `bin`,
    * `HostCommands`' `bin` and `Clipboard`'s `bin`).
    */
  def withCommands(shell: os.Path, opener: Opener, bins: Vector[os.Path], next: Vector[CliWord]): Vector[CliWord] =
    Vector(
      CliWord(shell.toString),
      CliWord("-c"),
      CliWord("""export BROWSER="$1" PATH="$2:$PATH"; shift 2; exec "$@""""),
      CliWord("with-commands"),
      CliWord((opener.bin / "xdg-open").toString),
      CliWord(bins.mkString(":"))
    ) ++ next

  /** Makes nono's state directory, and removes the sessions in it that are older than
    * `keepDays`. nono refuses to do it in a sandbox, thus it runs here, outside. A
    * failure gives a warning, and the agent starts all the same.
    */
  def cleanUp(nono: Nono, cwd: os.Path): ScriptT[Unit] = async[ScriptT] {
    IO.blocking(os.makeDir.all(nono.state, perms = "rwx------")).liftToScript.await
    removeOldProfiles(nono).liftToScript.await
    val _ = Vector("audit", "session")
      .traverse { kind =>
        val proc = os.proc(nono.program, kind, "cleanup", "--older-than", nono.keepDays.unwrap.toString)
        Proc.status(proc, cwd, stdout = Proc.devNull, stderr = Proc.devNull, env = nonoStateEnv(nono)).flatMap(status =>
          warn(msg"`${Proc.render(proc)}` failed (exit status $status).").unlessA(status.isSuccess)
        )
      }
      .liftToScript
      .await
  }

  /** Removes the profiles in `nono.profiles` that no start wrote in the last
    * `keepDays` (`profileInHome`): the profiles of older Home Manager generations.
    */
  def removeOldProfiles(nono: Nono): IO[Unit] = async[IO] {
    val now = IO.realTimeInstant.await
    val oldest = now.minusSeconds(nono.keepDays.unwrap.toLong * 24 * 60 * 60).toEpochMilli
    IO.blocking(
      if os.isDir(nono.profiles) then
        os.walk(nono.profiles).filter(p => os.isFile(p) && os.mtime(p) < oldest).foreach(os.remove(_))
    ).await
  }

  /** Writes nono's profile (`nono.profile`) into `file`, with the user's `home` in
    * place of `~` (`Json.inHome`), `rules` after its own Seatbelt rules, and
    * `approval` (`withApproval`), and gives `file`.
    */
  def profileInHome(
      nono: Nono,
      home: os.Path,
      file: os.Path,
      rules: Vector[SeatbeltRule],
      approval: Option[NonoApproval]
  ): IO[os.Path] =
    async[IO] {
      val key = "unsafe_macos_seatbelt_rules"
      def withRules(json: ujson.Value): ujson.Value = json match
        case ujson.Obj(fields) if rules.nonEmpty =>
          val own = fields.get(key).flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector.empty)
          ujson.Obj.from(fields.toVector.filterNot(_._1 == key) :+ (key -> ujson.Arr.from(own ++ rules.map(r => ujson.Str(r.unwrap)))))

        case other => other
      val json = withRules(Json.inHome(nono.profile, home))
      val text = approval.fold(json)(withApproval(json, _)).render()
      IO.blocking(os.makeDir.all(file / os.up, perms = "rwx------")).await
      Files.writeWhole(file, text).await
      file
    }

  /** The path of nono's profile for a session: in `nono.profiles`, with the name `name`.
    * With an approval, the profile has the session's socket, thus it goes next to the
    * socket.
    *
    * @param name
    *   The name of the settings in the store, and the variant of the mode
    *   (`profileName`). Thus each Home Manager generation and variant has its own
    *   file, and two sessions with the same `dir` write the same text into it.
    * @param dir
    *   Empty, or the project's own directory when the profile has the project's rules.
    */
  def profileFile(nono: Nono, name: os.RelPath, dir: os.RelPath, approvalSocket: Option[os.Path]): os.Path =
    approvalSocket.fold(nono.profiles / dir / name)(_ / os.up / "profile.json")

  /** `profile` with agent-approve as nono's approval backend for the network
    * (`Approval`): a request to a domain that is not listed asks it. A domain of
    * `deny_domain` and the requests that an endpoint rule refuses do not ask.
    *
    * HTTPS (port 443) to a domain that is not listed goes through `fallback`: nono
    * decrypts it, and asks about each request, with its method and path. A connection
    * to another port asks about the domain and the port only.
    */
  def withApproval(profile: ujson.Value, approval: NonoApproval): ujson.Value = profile match
    case ujson.Obj(fields) =>
      val backend = "agent-approve"
      val network = fields.get("network").flatMap(_.objOpt).map(_.toVector).getOrElse(Vector.empty)
      val allowDomain = network.collectFirst { case ("allow_domain", ujson.Arr(entries)) => entries.toVector }.getOrElse(Vector.empty)
      val more = Vector(
        "allow_domain" -> ujson.Arr.from(allowDomain :+ fallback),
        "approval_backends" -> ujson.Obj(
          backend -> ujson.Obj(
            "type" -> ujson.Str("webhook"),
            "url" -> ujson.Str(show"unix://${approval.socket}"),
            "timeout_secs" -> ujson.Num(approval.timeout.unwrap.toDouble)
          )
        ),
        "approval_defaults" -> ujson.Obj("backend" -> ujson.Str(backend))
      )
      val kept = network.filterNot((key, _) => more.exists(_._1 == key))
      ujson.Obj.from(fields.toVector.filterNot(_._1 == "network") :+ ("network" -> ujson.Obj.from(kept ++ more)))

    case other => other

  /** The `allow_domain` entry for all domains that the profile does not list
    * (packages/nono/fallback-route.patch): each request asks the approval backend. Its
    * rule matches each method and path, thus an answer for the session covers the
    * request's method on its domain.
    */
  val fallback: ujson.Value = ujson.Obj(
    "domain" -> ujson.Str("*"),
    "endpoint_policy" -> ujson.Obj(
      "approve" -> ujson.Arr(ujson.Obj("method" -> ujson.Str("*"), "path" -> ujson.Str("/**"))),
      "default" -> ujson.Obj("decision" -> ujson.Str("deny"))
    )
  )

  /** Linux: where bubblewrap shows the directory of agent-approve's socket
    * (`Approval`), for nono. Read-only: the agent cannot put a socket of its own there.
    */
  val approvalMount: os.Path = os.root / "run" / "agent-approval"

  /** macOS: the Seatbelt rules that keep the session of `project` out of the other
    * projects' entries, in each of `states` with `MoveIn.PathName` (Claude Code's
    * transcripts and memory), with the agents' home at `home`. The session reads and
    * changes only the project's own entry, and it cannot make an entry for another
    * project. It still sees the names of the entries. None: the name of the project's
    * entry is not known (`pathName`).
    *
    * On Linux, bubblewrap mounts the project's own copy instead
    * (`projectStateMounts`). Seatbelt cannot show a directory at the path of another,
    * thus the states with `MoveIn.Nothing` stay shared on macOS: the names of their
    * entries do not have the project.
    */
  /** Quotes a path for a Seatbelt SBPL string literal (`\` and `"` escaped). */
  def sbplQuote(path: os.Path): String =
    "\"" + path.toString.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  def ownProjectRules(home: os.Path, project: os.Path, states: Vector[ProjectState]): Option[Vector[SeatbeltRule]] =
    pathName(project).map(own =>
      states.collect { case ProjectState(path, MoveIn.PathName) =>
        val dir = home / path
        SeatbeltRule(
          "(deny file-read-data file-write* (require-all (subpath " + sbplQuote(dir) + ") (require-not (literal " +
            sbplQuote(dir) + ")) (require-not (subpath " + sbplQuote(dir / own) + "))))"
        )
      }
    )

  /** macOS: Seatbelt rules that keep hidden or denied subpaths inside granted extra
    * directories unreadable and unwritable.
    */
  def extraHiddenRules(paths: Vector[os.Path]): Vector[SeatbeltRule] =
    paths.map(p => SeatbeltRule("(deny file-read* file-write* (subpath " + sbplQuote(p) + "))"))

  /** nono finds its state in `$XDG_STATE_HOME/nono`. */
  def nonoStateEnv(nono: Nono): Env = Env(Map("XDG_STATE_HOME" -> (nono.state / os.up).toString))

  /** The directory in which each session makes a directory for its sockets
    * (`Session.socketDir`): on Linux XDG_RUNTIME_DIR, on macOS TMPDIR. Both are the
    * user's own.
    */
  /** Linux: where the sandbox shows the directory of the agent's instructions
    * (`SessionInstructions.dir`), read-only. Not in the agents' home: there, the agent
    * could put a file in place of the mount point.
    */
  val instructionsMount: os.Path = os.root / "run" / "agent-sandbox" / "instructions"

  def socketBase(backend: Backend): IO[Option[os.Path]] =
    val variable = backend match
      case _: Backend.Bubblewrap => "XDG_RUNTIME_DIR"
      case _: Backend.Seatbelt => "TMPDIR"
    IO(sys.env.get(variable).filter(_.startsWith("/")).map(os.Path(_)))

  /** The words of nono's `run`, with the profile at `profile` (where nono sees it)
    * and `options`, that run `next`.
    */
  def nono(s: Session, profile: os.Path, options: Vector[CliWord], next: Vector[CliWord]): Vector[CliWord] =
    val extra = s.extraDirs.flatMap { d =>
      val flag = d.access match
        case DirAccess.ReadOnly  => "--read"
        case DirAccess.ReadWrite => "--allow"
      CliWord.of(flag, d.path.unwrap)
    }
    // Linux: outside the agents' home (`instructionsMount`). macOS: in it already.
    val instructions = s.config.backend match
      case _: Backend.Bubblewrap => s.instructionsDir.toVector.flatMap(d => CliWord.of("--read", d.inside))

      case _: Backend.Seatbelt => Vector.empty
    // On macOS, only nono keeps a read-only project read-only.
    val projectFlag = s.config.access match
      case Access.Project(DirAccess.ReadOnly)                                => "--read"
      case Access.Project(DirAccess.ReadWrite) | Access.Home | Access.Update => "--allow"
    CliWord.of(s.config.nono.program, "run", "--silent", "--name", s.config.name.unwrap, "--profile", profile) ++
      options ++ s.project.toVector.flatMap(p => CliWord.of(projectFlag, p)) ++ extra ++ instructions ++ CliWord.of("--") ++ next

  /** bwrap's arguments that show each of `paths` that exists as empty (see
    * `Backend.Bubblewrap.hidden`).
    */
  def hide(paths: Vector[os.Path]): IO[Vector[CliWord]] =
    Files.existing(paths).flatMap(_.flatTraverse(p =>
      IO.blocking(os.isDir(p)).map(isDir =>
        if isDir then CliWord.of("--tmpfs", p) else CliWord.of("--ro-bind", "/dev/null", p)
      )
    ))

  /** Makes each of `config.fixed` that does not exist, from its `initial` file. Fails
    * when one is a link: the agent could change the file through the link's other
    * name.
    */
  def makeFixed(config: Config): ScriptT[Unit] =
    IO.blocking(config.installs.foreach(dir => os.makeDir.all(config.sandboxHome / dir))).liftToScript >>
    config.fixed.traverse_(fixed =>
      async[ScriptT] {
        val file = config.sandboxHome / fixed.path
        IO.blocking(
          if !os.exists(file, followLinks = false) then
            os.makeDir.all(file / os.up)
            os.write(file, os.read.bytes(fixed.initial), perms = "rw-------")
        ).liftToScript.await
        val sole = Files.isSoleLink(file).liftToScript.await
        failUnless(sole)(
          msg"$file is not a plain file (it is a link, or it has more than one name). Through the other name, the agent could change it. " +
            "Outside the sandbox, replace it with a copy of its text."
        ).await
      }
    )

  /** bwrap's arguments that show each of `config.fixed` and `config.installs`
    * read-only, with the agents' home at `home`. Before them, each directory between
    * the home and one of them is mounted at its own path, read-write. The agent cannot
    * rename a mount point, thus it cannot put a new directory with its own files in
    * the place of that directory.
    */
  def fixedMounts(config: Config, home: os.Path): Vector[CliWord] =
    val paths = config.fixed.map(_.path) ++ config.installs
    val dirs = paths
      .flatMap(p => (1 until p.segments.size).map(n => os.RelPath(p.segments.take(n).mkString("/"))))
      .distinct
      .filterNot(paths.contains)
      .sortBy(_.segments.size)
    dirs.flatMap(dir => CliWord.of("--bind", config.sandboxHome / dir, home / dir)) ++
      paths.flatMap(p => CliWord.of("--ro-bind", config.sandboxHome / p, home / p))

  /** `project`'s path with `-` for each character that is not a letter or a digit:
    * the name of its directory in Claude Code's ~/.claude/projects. Claude Code
    * shortens a name of more than 200 characters with a hash: then None.
    */
  def pathName(project: os.Path): Option[os.RelPath] =
    val name = project.toString.map(c => if c < 128 && c.isLetterOrDigit then c else '-')
    Option.when(name.length <= 200)(os.RelPath(name))

  /** Linux: bwrap's arguments that mount `project`'s copy of each of `b.projectState`
    * over the shared directory, with the agents' home at `home`. It makes a copy that
    * does not exist, and moves into it what its `moveIn` says.
    */
  def projectStateMounts(config: Config, b: Backend.Bubblewrap, project: os.Path, home: os.Path): IO[Vector[CliWord]] =
    IO.blocking {
      val store = b.projectStore / Files.projectId(project)
      b.projectState.flatMap { state =>
        val own = store / state.path
        val shared = config.sandboxHome / state.path
        if !os.exists(own) then
          os.makeDir.all(own, perms = "rwx------")
          state.moveIn match
            case MoveIn.PathName =>
              pathName(project).filter(name => os.exists(shared / name)).foreach(name => os.move(shared / name, own / name))

            case MoveIn.Nothing => ()
        os.makeDir.all(shared)
        CliWord.of("--bind", own, home / state.path)
      }
    }

  /** Linux: makes each of `dirs` in `project` that does not exist, and gives those
    * that it made. bubblewrap can show only a path that exists read-only.
    */
  def makeProjectDirs(project: os.Path, dirs: Vector[os.RelPath]): IO[Vector[os.Path]] =
    IO.blocking(dirs.map(project / _).filterNot(os.exists(_, followLinks = false)).map { dir =>
      os.makeDir(dir)
      dir
    })

  /** Linux: the command that starts the agent in bubblewrap. See `Backend.Bubblewrap`. */
  def bubblewrap(s: Session, b: Backend.Bubblewrap): IO[Vector[CliWord]] = async[IO] {
    val config = s.config
    val forwarding = config.forwarding
    // nono refuses to give the agent a directory that has its own state in it
    // (~/.nono, ~/.local/state/nono), so it cannot give the home. Thus nono gets a home
    // of its own, and the profile gives the agent the real HOME again.
    val nonoHome = os.root / "run" / "nono"
    // The profile, where nono sees it.
    val profile = nonoHome / "profile.json"
    def socket(f: Forward): os.Path = b.socketDir / show"${f.local}.sock"
    // Outside nono: from the socket to the server.
    def forwardOutside(next: Vector[CliWord]): Vector[CliWord] =
      s.forwarded.foldRight(next)((f, rest) =>
        forward(forwarding, CliWord(show"UNIX-LISTEN:${socket(f)},fork"), CliWord(show"TCP:${f.server}"), rest)
      )
    // Inside nono: from the agent's port to the socket.
    def forwardInside(next: Vector[CliWord]): Vector[CliWord] =
      s.forwarded.foldRight(next)((f, rest) =>
        forward(
          forwarding,
          CliWord(show"TCP-LISTEN:${f.local},bind=127.0.0.1,fork,reuseaddr"),
          CliWord(show"UNIX-CONNECT:${socket(f)}"),
          rest
        )
      )
    // The sockets of the session, each at its name in `socketDir`.
    val sockets = (Vector(config.opener.socket) ++ config.hostCommands.map(_.socket) ++ config.remoteCommands.map(_.socket) ++
      config.remoteCommands.map(_.scp.socket) ++ config.clipboard.map(_.socket) ++ config.sharedMcp.map(_.socket) ++
      config.gitSsh.map(_.socket) ++ config.dirApproval.map(_.socket) ++ config.worker.map(_.socket)).flatMap(name =>
      s.socketDir.toVector.flatMap(dir => CliWord.of("--bind-try", dir / name, b.socketDir / name))
    )
    // nono gets a home of its own, with its state from outside the sandbox.
    val forNono =
      CliWord.of("--tmpfs", nonoHome, "--setenv", "HOME", nonoHome, "--setenv", "XDG_STATE_HOME", nonoHome / "state") ++
        CliWord.of("--bind", config.nono.state, nonoHome / "state" / "nono", "--ro-bind", s.profile, profile)
    val program = CliWord.of(b.seccomp, config.javaNetwork) ++ s.program
    // The command that bwrap runs.
    val agent = config.network match
      case Network.Listed => forwardOutside(nono(s, profile, Vector.empty, forwardInside(program)))

      case Network.Open => nono(s, profile, CliWord.of("--sandbox-policy", "external"), program)

    // The user's files, and the agents' home.
    // The directories of `projectFixedDirs` that the sandbox made (including extra RW dirs).
    // Not in a read-only project: the sandbox does not change it, and the agent cannot.
    val rwExtraDirs = s.extraDirs.collect { case VerifiedExtraDir(p, DirAccess.ReadWrite) => p.unwrap }
    val rwProject = config.access match
      case Access.Project(DirAccess.ReadWrite)                              => s.project.toVector
      case Access.Project(DirAccess.ReadOnly) | Access.Home | Access.Update => Vector.empty
    val madeDirs = (rwProject ++ rwExtraDirs).traverse(makeProjectDirs(_, b.projectFixedDirs)).await.flatten
    val extraMounts: Vector[CliWord] = s.extraDirs
      .flatTraverse { d =>
        val dir = d.path.unwrap
        val flag = d.access match
          case DirAccess.ReadOnly  => "--ro-bind"
          case DirAccess.ReadWrite => "--bind"
        val protect = d.access match
          case DirAccess.ReadOnly  => IO.pure(Vector.empty)
          case DirAccess.ReadWrite => mounts(CliWord("--ro-bind"), (b.projectReadOnly ++ b.projectFixedDirs).map(dir / _))
        IO.pure(CliWord.of(flag, dir, dir)) |+| protect
      }
      .await
    // Hidden last, in each case: also over /nix and inside granted extra directories.
    val files = ((config.access, s.project) match
      case (Access.Project(write), Some(project)) =>
        // In a read-only project, the paths of `projectReadOnly` are read-only already.
        val projectMounts = write match
          case DirAccess.ReadWrite =>
            IO.pure(CliWord.of("--bind", project, project)) |+|
              mounts(CliWord("--ro-bind"), (b.projectReadOnly ++ b.projectFixedDirs).map(project / _))

          case DirAccess.ReadOnly => IO.pure(CliWord.of("--ro-bind", project, project))
        // `fixedMounts` before `readOnly`: a directory mounted over a path of
        // `readOnly` (~/.claude over ~/.claude/ide) would hide it.
        IO.pure(CliWord.of("--bind", config.sandboxHome, s.home) ++ fixedMounts(config, s.home)) |+|
          projectStateMounts(config, b, project, s.home) |+|
          IO.pure(extraMounts) |+|
          mounts(CliWord("--ro-bind"), config.readOnly) |+|
          projectMounts

      // Only the agents' home, at the user's home.
      case (Access.Update, _) => IO.pure(CliWord.of("--bind", config.sandboxHome, s.home) ++ fixedMounts(config, s.home))

      // The home's `readOnly` paths are in it.
      case _ =>
        IO.pure(
          CliWord.of("--ro-bind", s.home, s.home, "--bind", config.sandboxHome, config.sandboxHome) ++
            fixedMounts(config, config.sandboxHome)
        )
    ) |+| hide(b.hidden ++ s.extraHidden) |+|
      IO.pure(s.instructionsDir.toVector.flatMap(d => CliWord.of("--ro-bind", d.host, d.inside)))

    val runtimeDir = IO(sys.env.get("XDG_RUNTIME_DIR").filter(_.nonEmpty)).await
    val env = Env(s.env.unwrap + (SandboxEnvVar.Sockets.name -> b.socketDir.toString))
    // Outside the sandbox: removes the directories that the sandbox made, when they
    // are still empty after the sandbox stops.
    val removeMadeDirs =
      if madeDirs.isEmpty then Vector.empty
      else stopWithParent(config, CliWord.of(b.removeEmptyDirs) ++ madeDirs.map(d => CliWord(d.toString)))
    val bwrap = CliWord.of(b.bwrap) ++
      // When this program ends (the terminal closes), the agent ends too. In a PID
      // namespace of its own, it cannot see or signal the user's other processes, and
      // what it starts (build servers) ends with it.
      CliWord.of("--die-with-parent", "--unshare-pid", "--unshare-ipc", "--unshare-cgroup-try") ++
      CliWord.of("--clearenv") ++
      env.unwrap.toVector.sortBy(_._1).flatMap((n, v) => CliWord.of("--setenv", n, v)) ++
      systemDirs(b.system).await ++
      CliWord.of("--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp") ++
      // Empty, in place of the user's: it has the sockets of D-Bus, the display and
      // the keyring.
      runtimeDir.toVector.flatMap(dir => CliWord.of("--perms", "0700", "--tmpfs", dir)) ++
      files.await ++
      // Also when it forwards no port: nono refuses a profile with a path that does not
      // exist. `-try`: socat did not make the socket in time. For an MCP daemon sandbox,
      // bind-mount the host socket directory so `daemon.sock` appears outside the sandbox.
      s.daemonSocketDir.fold(CliWord.of("--tmpfs", b.socketDir))(dir => CliWord.of("--bind", dir, b.socketDir)) ++
      sockets ++
      s.approvalSocket.toVector.flatMap(socket => CliWord.of("--ro-bind", socket / os.up, approvalMount)) ++
      forNono ++ CliWord.of("--chdir", s.cwd, "--") ++ agent
    if removeMadeDirs.isEmpty then bwrap else inBackground(forwarding.shell, removeMadeDirs, bwrap)
  }

  /** macOS: makes a link in `sandboxHome` for each of `paths` that is in `home`, at the
    * same path relative to the home, to that path. The agent finds them at the paths
    * where its programs look (~/.config/git/config), and nono's profile lets it read
    * them only. It replaces a link that is there already. A file or directory that is
    * there gives a warning, and stays.
    */
  def linkReadOnly(home: os.Path, sandboxHome: os.Path, paths: Vector[os.Path]): IO[Unit] =
    paths.filter(_.startsWith(home)).traverse_ { path =>
      val link = sandboxHome / path.relativeTo(home)
      IO.blocking(os.isLink(link)).flatMap(isLink =>
        IO.blocking(os.exists(link, followLinks = false)).flatMap(exists =>
          if exists && !isLink then warn(msg"$link is not a link to $path. Thus the agent does not see $path.")
          else
            IO.blocking {
              if isLink then { val _ = os.remove(link) }
              os.makeDir.all(link / os.up)
              os.symlink(link, path)
            }
        )
      )
    }

  /** macOS: the command that starts the agent in nono. See `Backend.Seatbelt`.
    *
    * For each server that is not on the host's loopback, socat listens on the host's
    * 127.0.0.1:<local>, outside the sandbox. Other programs of the user can connect to
    * it too. When two sandboxes forward the same port, the socat of the first one
    * serves both. Another socat forwards nono's proxy from ::1 to 127.0.0.1, for the
    * Java programs. Without a free port, the Java programs have no network, and the
    * agent starts all the same.
    */
  def seatbelt(s: Session, b: Backend.Seatbelt): IO[Vector[CliWord]] = async[IO] {
    val config = s.config
    IO.blocking((b.tmp +: b.socketDirs).foreach(os.makeDir.all(_, perms = "rwx------"))).await
    val readOnly = Files.existing(config.readOnly).await
    linkReadOnly(s.home, config.sandboxHome, readOnly).await
    val reads = IO.blocking(readOnly.flatMap(p => CliWord.of(if os.isDir(p) then "--read" else "--read-file", p))).await
    val proxyPort = freeLoopbackPort.await
    if proxyPort.isEmpty then warn(msg"No free port for nono's proxy. Thus the Java programs have no network.").await
    val options =
      reads ++
        s.forwarded.flatMap(f => CliWord.of("--open-port", f.local.toString)) ++
        s.daemonPort.toVector.flatMap(port => CliWord.of("--open-port", port.toString)) ++
        s.socketDir.toVector.flatMap(dir => CliWord.of("--allow-unix-socket-dir", dir)) ++
        s.daemonSocketDir.toVector.flatMap(dir => CliWord.of("--allow", dir, "--allow-unix-socket-dir", dir)) ++
        proxyPort.toVector.flatMap(port => CliWord.of("--proxy-port", port.toString))
    // nono gets only the agent's environment, and its state from outside the sandbox.
    // nono's profile does not give XDG_STATE_HOME to the agent.
    val effectiveSocketDir = s.daemonSocketDir.orElse(s.socketDir)
    val env = Env(
      s.env.unwrap ++
        Map("HOME" -> config.sandboxHome.toString, "TMPDIR" -> b.tmp.toString) ++
        effectiveSocketDir.map(dir => SandboxEnvVar.Sockets.name -> dir.toString) ++
        nonoStateEnv(config.nono).unwrap
    )
    val agent =
      CliWord.of(b.env, "-i") ++ env.assignments ++ nono(s, s.profile, options, CliWord.of(config.javaNetwork) ++ s.program)
    // socat outside the sandbox, from `listen` to `to`.
    def outside(listen: String, to: String, next: Vector[CliWord]): Vector[CliWord] =
      inBackground(
        config.forwarding.shell,
        stopWithParent(config, CliWord.of(config.forwarding.socat, "-lf", "/dev/null", listen, to)),
        next
      )
    val withProxy = proxyPort.fold(agent)(port =>
      outside(show"TCP6-LISTEN:$port,bind=[::1],fork,reuseaddr", show"TCP:127.0.0.1:$port", agent)
    )
    s.forwarded
      .filterNot(_.onLoopback)
      .foldRight(withProxy)((f, rest) =>
        outside(show"TCP-LISTEN:${f.local},bind=127.0.0.1,fork,reuseaddr", show"TCP:${f.server}", rest)
      )
  }

  /** Runs the install sandbox with `args`, and gives its exit status. */
  def runInstall(install: Install, args: String*): IO[ExitStatus] =
    Proc.status(os.proc(install.sandbox, args), os.pwd)

  /** Installs the agent in the install sandbox when it is not installed. Else, at most
    * once a day and only on a terminal (a person can answer), it asks the install
    * sandbox for the latest version. When that is not the installed version, it asks
    * whether to update the agent. A failed look or update gives a warning, and the
    * agent starts all the same.
    */
  def installOrUpdate(config: Config, install: Install): ScriptT[Unit] = async[ScriptT] {
    val installed = IO.blocking(os.exists(config.sandboxHome / install.installed)).liftToScript.await
    if !installed then
      progress(msg"Installs ${config.name} in its install sandbox.").await
      val status = runInstall(install, "install").liftToScript.await
      failUnless(status.isSuccess)(msg"The install of ${config.name} failed (exit status $status).").await
    else
      val now = IO.realTimeInstant.liftToScript.await.toEpochMilli
      val last = IO.blocking(Option.when(os.exists(install.stamp))(os.mtime(install.stamp))).liftToScript.await
      val due = last.forall(_ < now - 24L * 60 * 60 * 1000)
      val terminal = Terminal.stdinIsTerminal.liftToScript.await
      if due && terminal && install.versions then checkUpdate(config, install).await
  }

  /** Asks the install sandbox for the installed and the latest version, and the user
    * whether to update the agent when they are not the same (a `v` before a version
    * does not count). It writes the stamp first: after a no, it asks again the next
    * day.
    */
  def checkUpdate(config: Config, install: Install): ScriptT[Unit] = async[ScriptT] {
    IO.blocking(os.write.over(install.stamp, "", createFolders = true)).liftToScript.await
    progress(msg"Looks for an update of ${config.name}.").await
    val (status, out) = Proc.output(os.proc(install.sandbox, "versions"), os.pwd).liftToScript.await
    out.unwrap.linesIterator.map(_.trim.stripPrefix("v")).filter(_.nonEmpty).toVector match
      case Vector(current, latest) if status.isSuccess =>
        if current != latest then
          val question = msg"${config.name} $latest is available (installed: $current). Update it now?"
          val answer = Terminal.confirm(question).liftToScript.await
          if answer == Answer.Yes then
            val result = runInstall(install, "install", latest).liftToScript.await
            if !result.isSuccess then
              warn(msg"The update of ${config.name} failed (exit status $result). ${config.name} starts as it was.").await

      case _ =>
        warn(msg"No versions of ${config.name} (exit status $status). ${config.name} starts without an update.").await
  }

  /** The state of `watch` in `home`, one line for each value or file, sorted:
    * `<file>: <path> = <value>` for a value of a JSON file, `<file>: sha256 <hash>` for
    * a file of `watch.trees`, `<file> -> <target>` for a link.
    */
  def watchedLines(home: os.Path, watch: Watch): IO[Vector[WatchedLine]] = async[IO] {
    val values = watchedValues(home, watch).await.map(_.unwrap)
    val files = IO
      .blocking(
        watch.trees
          .map(home / _)
          .filter(os.exists(_, followLinks = false))
          .flatMap(p =>
            if os.isDir(p, followLinks = false) then os.walk(p, followLinks = false).filterNot(os.isDir(_, followLinks = false))
            else Vector(p)
          )
          .filterNot(f => watch.ignore.exists(_.matches(f.relativeTo(home))))
      )
      .await
    val (links, regular) = IO.blocking(files.partition(os.isLink(_))).await
    val linkLines = links.traverse(linkLine(home, watch, _)).await.map(_.unwrap)
    val (jsonFiles, hashFiles) = regular.partition(f => watch.ignoreJson.exists(_.path.matches(f.relativeTo(home))))
    val (parsedJsonLines, unparsedJsonFiles) = jsonFiles
      .traverse { file =>
        val rel = file.relativeTo(home)
        val ignored = watch.ignoreJson.filter(_.path.matches(rel)).flatMap(_.keys)
        Files.readIfExists(file).map { text =>
          text.flatMap(Json.read) match
            case Some(json) =>
              val stripped = ignored.foldLeft(json)((acc, keys) => Json.without(acc, keys.toList))
              Left(Json.leaves(stripped, JsonPath("")).map(leaf => show"$rel: ${leaf.line}"))

            // Not valid JSON: fail closed and hash the file.
            case None => Right(file)
        }
      }
      .await
      .partitionMap(identity)
    val hashes = Files.sha256(watch.sha256sum, hashFiles ++ unparsedJsonFiles).await
    (values ++ linkLines ++ parsedJsonLines.flatten ++ hashes.map(h => show"${h.file.relativeTo(home)}: sha256 ${h.hash}")).distinct.sorted
      .map(WatchedLine(_))
  }

  /** The line of `link`, a link in `home`: `<file> -> <target>`. When the link and the
    * same file in `watch.trustedLinks` both resolve to one path in the Nix store, the
    * target is the path in `watch.trustedLinks`. Thus a new generation of the trusted
    * files does not change the line, but a link to another file does.
    */
  def linkLine(home: os.Path, watch: Watch, link: os.Path): IO[WatchedLine] = async[IO] {
    val file = link.relativeTo(home)
    val target = IO.blocking(os.readLink(link).toString).await
    val trusted = watch.trustedLinks.map(_ / file).filterA(sameStoreFile(link, _)).await
    WatchedLine(show"$file -> ${trusted.fold(target)(_.toString)}")
  }

  /** Whether `a` and `b` both resolve to one path in the Nix store. A path out of the
    * store can change after the check, thus it never counts.
    */
  def sameStoreFile(a: os.Path, b: os.Path): IO[Boolean] =
    (RealPath.resolve(a), RealPath.resolve(b)).mapN((x, y) =>
      x.zip(y).exists((p, q) => p.unwrap == q.unwrap && p.unwrap.startsWith(os.root / "nix" / "store"))
    )

  /** The lines of the values of `watch.json` in `home`: `<file>: <path> = <value>`. */
  def watchedValues(home: os.Path, watch: Watch): IO[Vector[WatchedLine]] =
    watch.json.flatTraverse(w =>
      Files
        .readIfExists(home / w.path)
        .map(_.flatMap(Json.read).toVector.flatMap(json =>
          w.keys.flatMap(keys => Json.leavesAt(json, keys.toList)).map(leaf => WatchedLine(show"${w.path}: ${leaf.line}"))
        ))
    )

  /** jj with `args` in the review's repository, with its own configuration. Fails with
    * jj's output.
    */
  def reviewJj(review: Review, args: os.Shellable*): ScriptT[Stdout] =
    Proc.outputOr(os.proc((review.jj: os.Shellable) +: args*), review.repo, stderr = Stderr.IntoOutput, env = reviewEnv(review))(out =>
      msg"`${Proc.render(os.proc(("jj": os.Shellable) +: args*))}` in ${review.repo} failed: $out."
    )

  /** The environment of jj and of the review's command: jj first on PATH, and the fixed
    * configuration of jj.
    */
  def reviewEnv(review: Review): Env =
    val path = sys.env.get("PATH").fold(show"${review.jj / os.up}")(p => show"${review.jj / os.up}:$p")
    Env(Map("JJ_CONFIG" -> review.jjConfig.toString, "PATH" -> path))

  /** Writes the state of `watch` in `home` into the working copy (`@`) of the review's
    * repository, and makes the repository the first time. jj takes also the files that
    * a `.gitignore` of the agent would hide. A file that jj did not take gives a
    * warning: the review does not show it, but the report of the changes does.
    */
  def snapshotWatched(home: os.Path, watch: Watch): ScriptT[Unit] = async[ScriptT] {
    val review = watch.review
    val values = review.repo / "values.txt"
    val copies = review.repo / "home"
    if !IO.blocking(os.exists(review.repo / ".jj")).await then
      IO.blocking(os.makeDir.all(review.repo, perms = "rwx------")).await
      val _ = reviewJj(review, "git", "init").await
    val _ = Proc.capture(os.proc(review.coreutils / "rm", "-rf", "--", copies, values), review.repo).await
    IO.blocking(os.makeDir(copies)).await
    val trees = IO.blocking(watch.trees.filter(t => os.exists(home / t, followLinks = false))).await
    if trees.nonEmpty then
      val copy = os.proc(review.coreutils / "cp", "-a", "--parents", "--", trees.map(_.toString), copies)
      val _ = Proc.capture(copy, home).await
      IO.blocking(
        os.walk(copies, followLinks = false)
          .filterNot(os.isDir(_, followLinks = false))
          .filter(f => watch.ignore.exists(_.matches(f.relativeTo(copies))))
          .foreach(f => { val _ = os.remove(f) })
      ).await
    val valueLines = watchedValues(home, watch).await
    IO.blocking(os.write(values, valueLines.map(line => show"$line\n").mkString)).await
    val _ = reviewJj(review, "file", "track", "--include-ignored", "home", "values.txt").await
    val tracked = reviewJj(review, "file", "list", "-r", "@").await.unwrap.linesIterator.toSet
    val copied = IO
      .blocking(os.walk(copies, followLinks = false).filterNot(os.isDir(_, followLinks = false)).map(_.relativeTo(review.repo)))
      .await
    val missing = copied.filterNot(file => tracked(file.toString))
    if missing.nonEmpty then
      warn(msg"The review does not show these files, but the list of the changes does: ${missing.mkString(", ")}.").await
  }

  /** Runs the review's command in its repository. A command that fails, or that does
    * not start, gives a warning.
    */
  def showChanges(review: Review): IO[Unit] =
    // `env` looks up the command on `reviewEnv`'s PATH (Scala Native's ProcessBuilder
    // looks up on the parent's PATH only).
    Proc
      .foreground(os.proc(review.coreutils / "env", "--", review.command.unwrap), review.repo, reviewEnv(review))
      .attempt
      .flatMap {
        case Right(status) if status.isSuccess => IO.unit

        case Right(status) => warn(msg"`${Proc.render(os.proc(review.command.unwrap))}` exited with $status.")

        case Left(error) =>
          warn(msg"`${Proc.render(os.proc(review.command.unwrap))}` did not start: ${String.valueOf(error.getMessage)}.")
      }

  /** Asks whether to start the agent. With a review (`review`), `d` shows the changes,
    * and then the question comes again.
    */
  def askToStart(config: Config, review: Option[Review]): IO[StartChoice] =
    val question = review.fold(msg"Start ${config.name}?")(_ => msg"Start ${config.name}? (d: show the changes)")
    val others = Vector(Reply(ReplyKey("y"), StartChoice.Start)) ++
      review.map(_ => Reply(ReplyKey("d"), StartChoice.ShowChanges)).toVector
    Terminal.ask(question, Reply(ReplyKey("n"), StartChoice.Stop), others).flatMap {
      case StartChoice.ShowChanges => review.traverse_(showChanges) >> askToStart(config, review)

      case choice => IO.pure(choice)
    }

  /** The report of a change of `file`: a line with the file and what changed, then the
    * line that went away (`before`) and the line that came (`after`). For a link, the
    * end that the two targets share is on a line of its own.
    */
  def changedLines(file: os.RelPath, before: WatchedLine, after: WatchedLine): Vector[String] =
    val old = before.detail.shortStoreHashes
    val now = after.detail.shortStoreHashes
    val (what, pair) = after.kind match
      case WatchedKind.Content => ("the content changed", PathPair(old, now, None))
      case WatchedKind.Link    => ("the link points to another file", PathPair.of(old, now))
      case WatchedKind.Value   => ("a value changed", PathPair(old, now, None))
    Vector(show"   ~ $file: $what", show"       before: ${pair.first}", show"       after:  ${pair.second}") ++
      pair.sharedEnd.map(end => show"       …:      $end").toVector

  /** `line` with only the first characters of each hash of the Nix store. */
  def shortLine(line: WatchedLine): PathText = PathText(line.unwrap).shortStoreHashes

  /** Compares `watch` with its state at the last start. The first time, and when
    * nothing changed, it only writes the state. Else it shows what changed
    * (`changedLines` for a file with one old and one new line, else the lines that went
    * away (`-`) and came (`+`)), and on a terminal asks whether to start the agent. A
    * no stops it, and the next start asks again. Without a terminal (an editor), it
    * gives a warning, and the agent starts. The state stays as it was, thus the next
    * start on a terminal asks.
    */
  def checkWatched(config: Config, watch: Watch): ScriptT[Unit] = async[ScriptT] {
    val current = watchedLines(config.sandboxHome, watch).liftToScript.await
    val previous = Files
      .readIfExists(watch.stamp)
      .liftToScript
      .await
      .flatMap(Json.read)
      .flatMap(_.arrOpt)
      .map(_.toVector.flatMap(_.strOpt).map(WatchedLine(_)))
    val save = IO.blocking(
      os.write.over(watch.stamp, ujson.Arr.from(current.map(line => ujson.Str(line.unwrap))).render(), createFolders = true)
    )

    // The state now becomes the accepted state of the review (`@-`).
    val accept = (snapshotWatched(config.sandboxHome, watch) >>
      reviewJj(watch.review, "commit", "-m", show"Accepted at a start of ${config.name}.")).orWarn.void
    val hasReview = IO.blocking(os.exists(watch.review.repo / ".jj")).liftToScript.await
    previous match
      case None => (save >> accept).liftToScript.await

      // The first start with the review: the state now is its base.
      case Some(old) if old == current => if !hasReview then accept.liftToScript.await

      case Some(old) =>
        val review = snapshotWatched(config.sandboxHome, watch).orWarn.liftToScript.await.as(watch.review)
        val header = show"⚠️  Since the last start of ${config.name}, these changed in ${config.sandboxHome}. All sessions of all projects use them. If you did not change them, an agent in the sandbox did:"
        val gone = old.diff(current)
        val came = current.diff(old)
        val summarized = (line: WatchedLine) => watch.summarized.exists(s => line.isIn(s.path))
        val goneByFile = gone.filterNot(summarized).groupBy(_.file)
        val cameByFile = came.filterNot(summarized).groupBy(_.file)

        // A file with one line that went away and one that came: one change, before and
        // after. Else each line, with `-` or `+`.
        val listed = (goneByFile.keySet ++ cameByFile.keySet).toVector.sortBy(_.toString).flatMap { file =>
          (goneByFile.getOrElse(file, Vector.empty), cameByFile.getOrElse(file, Vector.empty)) match
            case (Vector(before), Vector(after)) => changedLines(file, before, after)

            case (before, after) =>
              before.map(line => show"   - ${shortLine(line)}") ++ after.map(line => show"   + ${shortLine(line)}")
        }

        // For each summarized directory with changes: its message, then one line for
        // each file. A file that was in `old` and is still in `current` changed.
        val summaries = watch.summarized.flatMap { s =>
          val oldFiles = old.filter(_.isIn(s.path)).map(_.file).toSet
          val currentFiles = current.filter(_.isIn(s.path)).map(_.file).toSet
          val changedFiles = (gone.filter(_.isIn(s.path)) ++ came.filter(_.isIn(s.path))).map(_.file).toSet
          val files = changedFiles.toVector.sortBy(_.toString).map { file =>
            val kind = if !oldFiles(file) then "new" else if !currentFiles(file) then "removed" else "changed"
            show"       $kind ${file.relativeTo(s.path)}"
          }
          if files.isEmpty then Vector.empty else show"   ~ ${s.path}: ${s.about}" +: files
        }
        val lines = listed ++ summaries
        Output.plain.error(show"\n${header.styledError(Style.Bold, Style.Yellow)}\n${lines.mkString("\n")}\n").liftToScript.await
        if Terminal.stdinIsTerminal.liftToScript.await then
          val answer = askToStart(config, review).liftToScript.await
          failUnless(answer == StartChoice.Start)(
            msg"${config.name} did not start. Examine these files outside the sandbox. The next start asks again."
          ).await
          // The working copy has the state now: commit it.
          val _ = review.traverse_(r => reviewJj(r, "commit", "-m", show"Accepted at a start of ${config.name}.")).orWarn.await
          save.liftToScript.await
        else warn(msg"No terminal to ask: ${config.name} starts. The next start on a terminal asks again.").await
  }

  /** The settings of `ssh <host> <command>` and of scp for `hosts`
    * (`RemoteCommands`), after the probes of each host. None without hosts. Fails when
    * the mode does not take hosts, when there is no socket directory, or when a probe
    * fails. A host of `--ssh-linux` or `--ssh-macos` without SFTP only gets no scp.
    */
  def startRemote(config: Config, hosts: RemoteHosts, socketDir: Option[os.Path]): ScriptT[Option[RemoteStart]] =
    if hosts.isEmpty then none[RemoteStart].pure[ScriptT]
    else
      async[ScriptT] {
        val remote = config.remoteCommands
          .toRight(
            msg"${config.name} does not take ${RemoteSsh.flagsText}: it reads your home or sends data only to the agent's API, and a command or a copy on a host can send data anywhere."
          )
          .orFail
          .await
        failUnless(socketDir.isDefined)(msg"No directory for the sockets of the sandbox. Thus ${RemoteSsh.flagsText} cannot work.").await
        val all = (hosts.ssh.map(_.host) ++ hosts.scp).distinct
        progress(msg"Checks ${all.mkString(", ")} over ssh.").await
        hosts.ssh.traverse_(h => RemoteSsh.runProbe(remote.ssh, h, remote.probeTimeout).liftToScript.flatMap(_.orFail)).await
        // A host of --scp must have SFTP. A host of --ssh-linux or --ssh-macos only
        // gets no scp without it.
        val scpHosts = all.filterA(host =>
          RemoteSsh.runSftpProbe(remote.ssh, host, remote.probeTimeout).liftToScript.flatMap {
            case Right(()) => true.pure[ScriptT]

            case Left(why) if !hosts.scp.contains(host) =>
              warn(why + show" Thus the agent cannot use scp with $host.").liftToScript.as(false)

            case Left(why) => fail[Boolean](why)
          }
        ).await
        Some(RemoteStart(remote, scpHosts))
      }

  /** The worker of `wanted` (`--worker`) for the session of the sandbox `pid` in
    * `project`. None without a worker. Fails when the mode does not take a worker, when
    * the settings do not have it, or when there is no socket directory.
    */
  def startWorker(
      config: Config,
      wanted: Option[WorkerName],
      socketDir: Option[os.Path],
      project: Option[os.Path],
      pid: Pid
  ): ScriptT[Option[WorkerStart]] =
    wanted.traverse(name =>
      async[ScriptT] {
        val writableProject = config.access match
          case Access.Project(DirAccess.ReadWrite)                              => true
          case Access.Project(DirAccess.ReadOnly) | Access.Home | Access.Update => false
        val broker = config.worker
          .filter(_ => writableProject)
          .toRight(
            msg"${config.name} does not take --worker: it reads your home, does not change the project, or sends data only to the agent's API."
          )
          .orFail
          .await
        failUnless(broker.workers.contains(name))(
          msg"The settings have no worker $name (there are: ${broker.workers.mkString(", ")})."
        ).await
        failUnless(socketDir.isDefined)(msg"No directory for the sockets of the sandbox. Thus --worker cannot work.").await
        val root = project.toRight(msg"--worker needs a project.").orFail.await
        val millis = IO.realTime.liftToScript.await.toMillis
        val id = WorkerSessionId.parse(show"$pid-$millis").orFail.await
        progress(msg"The agent gives prompts to the worker $name with agent-worker. It works in $root outside the sandbox.").await
        WorkerStart(broker, WorkerSession(name, id, pid, root))
      }
    )

  /** Resolves Nix, saved, one-shot, and CLI `--ro`/`--rw` directories for a session. */
  def resolveExtraDirs(
      config: Config,
      home: os.Path,
      project: Option[os.Path],
      platform: HostPlatform
  ): ScriptT[ResolvedExtraDirs] =
    (config.access, project, config.dirAccess) match
      case (Access.Project(_), Some(root), Some(da)) =>
        async[ScriptT] {
          val darwinTmpDir = IO(sys.env.get("TMPDIR").filter(_.startsWith("/")).map(os.Path(_))).liftToScript.await
          val protection = DirProtection(home, da.homeHidden, da.protectedDirs, config.readOnly, platform, darwinTmpDir)
          val allDirRules = DirPolicy.loadRules(da.rules, da.saved).liftToScript.await
          val ruleGrants = DirPolicy.activeGrants(allDirRules, root)
          val onceFile = da.onceDir / Files.projectId(root)
          val onceGrants = DirPolicy.readOnce(onceFile).liftToScript.await

          val verifiedSaved = (ruleGrants ++ onceGrants).flatTraverse { grant =>
            DirPolicy.validate(grant.path, grant.access, project, protection).liftToScript.flatMap {
              case Left(why) =>
                warn(msg"Skipping extra directory ${grant.path}: $why").liftToScript.as(Vector.empty)

              case Right(verified) => Vector(verified).pure[ScriptT]
            }
          }.await

          val cliRaw = IO(sys.env.get(SandboxEnvVar.ExtraDirs.name).filter(_.nonEmpty)).liftToScript.await
          val cliGrants = cliRaw match
            case None => Vector.empty

            case Some(json) =>
              scala.util
                .Try(upickle.default.read[Vector[ExtraDir]](json))
                .toEither
                .leftMap(e => msg"Invalid ${SandboxEnvVar.ExtraDirs}: ${e.getMessage}.")
                .orFail
                .await

          val verifiedCli = cliGrants.traverse(grant =>
            DirPolicy.validate(grant.path, grant.access, project, protection).liftToScript.flatMap(_.orFail)
          ).await

          val normalized = DirPolicy.normalize(verifiedSaved ++ verifiedCli)
          val hiddenProtected = DirPolicy.hiddenInside(normalized, protection).liftToScript.await
          val hiddenDenied = DirPolicy.deniedInside(allDirRules, root, normalized).liftToScript.await
          val hidden = (hiddenProtected ++ hiddenDenied).distinct
          if normalized.nonEmpty then
            progress(msg"Extra directories: ${normalized.map(d => show"${d.path} (${d.access.label})").mkString(", ")}.").await
          val onceToConsume = da.onceConsumption match
            case OnceConsumption.Consume => Some(onceFile)
            case OnceConsumption.Keep    => None
          ResolvedExtraDirs(normalized, hidden, onceToConsume)
        }

      case _ => ResolvedExtraDirs(Vector.empty, Vector.empty, None).pure[ScriptT]

  def program(cliArgs: CliArgs): ScriptT[ExitCode] = async[ScriptT] {
    val Configured(file, args) = Service.parse(command, cliArgs).await
    val started = Started.read(file).await
    val config = started.config
    val prefix = SessionResume.takePrefix(config.name).liftToScript.await
    val interactive = SessionResume.isInteractive.liftToScript.await
    val home = IO(os.home).await
    // The install sandbox starts in the agents' home.
    val cwd = config.access match
      case Access.Update =>
        config.backend match
          case _: Backend.Bubblewrap => home

          case _: Backend.Seatbelt => config.sandboxHome

      case _ => IO(os.pwd).await
    val project = config.access match
      case Access.Project(_) =>
        val root = VcsRoot.of(cwd).await.getOrElse(cwd)
        failUnless(!home.startsWith(root))(
          msg"The project would be $root, and the agent would see all of $home. Run it in the directory of a project."
        ).await
        Some(root)

      // The sandbox shows only the home: the agent cannot start outside it.
      case Access.Home =>
        failUnless(cwd.startsWith(home))(msg"The agent sees only $home. Run it in $home or in a directory in it.").await
        None

      case Access.Update => None

    IO.blocking(os.makeDir.all(config.sandboxHome, perms = "rwx------")).await
    makeFixed(config).await
    config.install.traverse_(installOrUpdate(config, _)).await
    config.watch.traverse_(checkWatched(config, _)).await
    config.backend match
      case b: Backend.Bubblewrap => checkAppArmor(b.bwrap).await

      case _: Backend.Seatbelt => ()
    progress(msg"Removes the old sessions of nono.").await
    cleanUp(config.nono, cwd).await
    val forwarded = ports(config.forwarding.portVars).await.map(Forward.loopback) ++ config.forwarding.tcp
    forwarded.groupBy(_.local).values.find(_.size > 1).traverse_(same =>
      fail[Unit](msg"These forward the same port ${same.head.local} of the agent: ${same.map(_.server).mkString(", ")}.")
    ).await
    val opener = config.opener
    val hostCommands = config.hostCommands
    val clipboard = config.clipboard
    val sharedMcp = config.sharedMcp
    val dirApproval = config.dirApproval

    val platform = config.backend match
      case _: Backend.Bubblewrap => HostPlatform.Linux
      case _: Backend.Seatbelt   => HostPlatform.Darwin

    val resolvedDirs = resolveExtraDirs(config, home, project, platform).await
    val extraDirs = resolvedDirs.dirs
    val extraHidden = resolvedDirs.hidden
    val onceFileToConsume = resolvedDirs.onceFile
    val daemonSocketDir = config.daemonSocket match
      case None => None

      case Some(_) =>
        val dir = IO(sys.env.get(SandboxEnvVar.DaemonSocketDir.name).filter(_.nonEmpty))
          .liftToScript
          .await
          .toRight(msg"${SandboxEnvVar.DaemonSocketDir} is not set.")
          .orFail
          .await
        Some(os.Path(dir))
    val daemonPort = config.daemonSocket match
      case None => None

      case Some(_) =>
        Some(freeLoopbackPort.liftToScript.await.toRight(msg"No free loopback port for the shared MCP daemon.").orFail.await)
    val pid = IO(scala.scalanative.posix.unistd.getpid()).await
    // The directory of the sockets of `Opener`, `HostCommands` and `Clipboard`, for this sandbox:
    // each agent has its own login pages and commands. When it cannot be made (for
    // example, in a sandbox of the agents), there are no sockets.
    def sessionDir(name: os.RelPath): IO[Option[os.Path]] =
      socketBase(config.backend).flatMap(_.flatTraverse(base =>
        val dir = base / "agent-sandbox" / name
        IO.blocking(os.makeDir.all(dir, perms = "rwx------")).attempt.map(_.toOption.as(dir))
      ))
    val socketDir = sessionDir(os.rel / show"$pid").await
    val wantedWorker = Worker.take.liftToScript.await.orFail.await
    val worker = startWorker(config, wantedWorker, socketDir, project, Pid(pid)).await
    val remoteHosts = RemoteSsh.fromEnv.liftToScript.await.orFail.await
    val remoteStart = startRemote(config, remoteHosts, socketDir).await
    val remote = remoteStart.map(_.commands)
    // The agents' home in the sandbox.
    val insideHome = (config.backend, config.access) match
      case (_: Backend.Bubblewrap, Access.Project(_) | Access.Update) => home

      case (_: Backend.Bubblewrap, Access.Home) => config.sandboxHome

      case (_: Backend.Seatbelt, _) => config.sandboxHome
    // What the mode and the flags of this session give the agent, as words before its
    // own arguments (`SessionInstructions`).
    val instructionsText = (config.instructions, started.variant).mapN((i, variant) =>
      SessionInstructions.text(
        i,
        variant,
        SessionAdds(extraDirs.map(d => ExtraDir(d.path.unwrap, d.access)), remoteHosts, worker.map(_.session.worker))
      )
    )
    val noDir = Resource.pure[IO, Option[SessionDir]](None)
    val (instructionsDir, removeInstructionsDir) = (config.instructions, instructionsText)
      .mapN((i, text) =>
        config.backend match
          // Outside the agents' home, and read-only at `instructionsMount` in the sandbox
          // (`bubblewrap`): no agent can change it.
          case _: Backend.Bubblewrap =>
            Resource.eval(socketBase(config.backend)).flatMap {
              case None => noDir

              case Some(base) =>
                SessionInstructions.dir(i.way, text, base / "agent-sandbox", os.rel / "instructions", Pid(pid), _ => instructionsMount)
            }

          // Seatbelt cannot mount a directory: it stays in the agents' home, at the same
          // path in the sandbox.
          case _: Backend.Seatbelt =>
            SessionInstructions.dir(i.way, text, config.sandboxHome, SessionInstructions.homeDirs, Pid(pid), host => host)
      )
      .getOrElse(noDir)
      .allocated
      .await
    val instructionWords = (config.instructions, instructionsText)
      .mapN((i, text) => SessionInstructions.words(i.way, text, instructionsDir))
      .toVector
      .flatten
    val scpHosts = remoteStart.toVector.flatMap(_.scpHosts)
    // The answers "for this session" of agent-host-command's dialogs, in a directory of
    // their own: the agent gets `socketDir`. A file of an old session with the same PID
    // goes away.
    val rulesDir = remote.flatTraverse(_ => sessionDir(os.rel / show"$pid-ssh")).await
    def sessionFile(name: String): IO[Option[os.Path]] =
      rulesDir.traverse(dir => IO.blocking(os.remove(dir / name, checkExists = false)).as(dir / name))
    val sshSessionRules = sessionFile("session-rules").await
    val scpSessionRules = sessionFile("scp-session-rules").await
    val remoteEnv = Env(
      RemoteSsh.env(remoteHosts).unwrap ++
        sshSessionRules.map(file => SandboxEnvVar.SshSessionRules.name -> file.toString) ++
        scpSessionRules.map(file => SandboxEnvVar.ScpSessionRules.name -> file.toString) ++
        remote.fold(Map.empty[String, String])(_ => RemoteSsh.scpEnv(scpHosts).unwrap)
    )
    val remoteAgentEnv = Env(
      remote.fold(Map.empty[String, String])(_ =>
        Map(SandboxEnvVar.SshHosts.name -> remoteHosts.ssh.map(_.host.unwrap).mkString(" ")) ++
          RemoteSsh.scpEnv(scpHosts).unwrap
      )
    )
    // agent-approve's socket, in a directory of its own: the agent gets `socketDir`.
    // Without it, a request to a domain that is not listed fails without a question.
    val approvalSocket = config.approval
      .flatTraverse(a => sessionDir(os.rel / show"$pid-approval").map(_.map(_ / a.socket)))
      .await
    // Where nono sees the socket.
    val nonoApproval = approvalSocket.zip(config.approval).map((socket, a) =>
      config.backend match
        case _: Backend.Bubblewrap => NonoApproval(approvalMount / socket.last, a.timeout)

        case _: Backend.Seatbelt => NonoApproval(socket, a.timeout)
    )
    // Outside the sandbox: socat, which runs `receiver` for each connection on `socket`,
    // with the connection as its input and output. `-t`: how long socat waits for
    // `receiver` after the agent sent its request.
    def listen(
        socket: Option[os.Path],
        receiver: os.Path,
        wait: Seconds,
        next: Vector[CliWord],
        includeStderr: Boolean = true
    ): Vector[CliWord] =
      socket.fold(next)(socket =>
        val execAddr = if includeStderr then show"EXEC:$receiver,stderr" else show"EXEC:$receiver"
        inBackground(
          config.forwarding.shell,
          stopWithParent(
            config,
            CliWord.of(config.forwarding.socat, "-lf", "/dev/null", "-t", wait.unwrap.toString) ++
              CliWord.of(show"UNIX-LISTEN:$socket,fork,unlink-early", execAddr)
          ),
          next,
          Some(socket)
        )
      )
    // When xdg-open starts the browser, the URL can take long to open.
    def openerOutside(next: Vector[CliWord]): Vector[CliWord] =
      listen(socketDir.map(_ / opener.socket), opener.receiver, Seconds(30), next)
    def hostCommandsOutside(next: Vector[CliWord]): Vector[CliWord] =
      hostCommands.fold(next)(h => listen(socketDir.map(_ / h.socket), h.receiver, h.answerWait, next))
    def remoteOutside(next: Vector[CliWord]): Vector[CliWord] =
      remote.fold(next)(r => listen(socketDir.map(_ / r.socket), r.receiver, r.answerWait, next))
    // Without `stderr`: the connection carries only SFTP's packets.
    def scpOutside(next: Vector[CliWord]): Vector[CliWord] =
      remote.map(_.scp).filter(_ => scpHosts.nonEmpty).fold(next)(s =>
        listen(socketDir.map(_ / s.socket), s.receiver, s.answerWait, next, includeStderr = false)
      )
    def clipboardOutside(next: Vector[CliWord]): Vector[CliWord] =
      clipboard.fold(next)(c => listen(socketDir.map(_ / c.socket), c.receiver, c.answerWait, next))
    def sharedMcpOutside(next: Vector[CliWord]): Vector[CliWord] =
      sharedMcp.fold(next)(m => listen(socketDir.map(_ / m.socket), m.receiver, Seconds(10), next, includeStderr = false))
    // Without `stderr`: the connection carries only git's data. ssh writes its messages
    // to its log.
    def gitSshOutside(next: Vector[CliWord]): Vector[CliWord] =
      config.gitSsh.fold(next)(g =>
        listen(socketDir.map(_ / g.socket), g.receiver, g.answerWait, next, includeStderr = false)
      )
    def dirApprovalOutside(next: Vector[CliWord]): Vector[CliWord] =
      dirApproval.fold(next)(d => listen(socketDir.map(_ / d.socket), d.receiver, d.answerWait, next))
    // Without `stderr`: the connection carries only the request and the answer.
    def workerOutside(next: Vector[CliWord]): Vector[CliWord] =
      worker.fold(next)(w =>
        listen(socketDir.map(_ / w.broker.socket), w.broker.receiver, w.broker.answerWait, next, includeStderr = false)
      )
    def approvalOutside(next: Vector[CliWord]): Vector[CliWord] =
      config.approval.fold(next)(a => listen(approvalSocket, a.receiver, a.timeout, next))
    // macOS: the profile of a project keeps its session out of the other projects'
    // transcripts and memory. Each project then has a profile of its own.
    val projectRules = ((config.backend, project) match
      case (b: Backend.Seatbelt, Some(root)) =>
        ownProjectRules(config.sandboxHome, root, b.projectState) match
          case Some(rules) => rules

          case None =>
            warn(
              msg"The path of $root is too long for the name of its transcripts. Thus this session can read and change the transcripts and memory of the other projects."
            ).liftToScript.await
            Vector.empty

      case _ => Vector.empty) ++ extraHiddenRules(extraHidden)
    val profileDir = project.filter(_ => projectRules.nonEmpty).fold(os.rel)(Files.projectId)
    val daemonEnv = Env(
      daemonPort.map(p => SandboxEnvVar.McpPort.name -> p.value.toString).toMap ++
        project.filter(_ => daemonPort.isDefined).map(p => SandboxEnvVar.McpWorkspace.name -> p.toString)
    )
    val baseEnv = environment(config.keepEnv, config.setEnv).await
    val resolvedProfile = profileInHome(
      config.nono,
      home,
      profileFile(config.nono, started.profileName, profileDir, approvalSocket),
      projectRules,
      nonoApproval
    ).liftToScript.await
    val baseProgram =
      withCommands(
        config.forwarding.shell,
        opener,
        Vector(opener.bin) ++ remote.map(_.bin) ++ remote.map(_.scp.bin).filter(_ => scpHosts.nonEmpty) ++ hostCommands.map(_.bin) ++ clipboard.map(_.bin) ++
          sharedMcp.map(_.bin) ++ dirApproval.map(_.bin) ++ worker.map(_.broker.bin),
        CliWord.of(config.program)
      ) ++ instructionWords ++ args.unwrap.map(CliWord(_))
    def buildCommand(sessionFile: Option[SessionFile]): IO[CommandWords] =
      val resumeEnv = sessionFile.fold(Map.empty[String, String])(f =>
        Map(SandboxEnvVar.SessionFile.name -> f.inside.toString)
      )
      val session = Session(
        config = config,
        cwd = cwd,
        home = home,
        project = project,
        extraDirs = extraDirs,
        extraHidden = extraHidden,
        forwarded = forwarded,
        socketDir = socketDir,
        daemonSocketDir = daemonSocketDir,
        daemonPort = daemonPort,
        approvalSocket = approvalSocket,
        env = Env(baseEnv.unwrap ++ daemonEnv.unwrap ++ remoteAgentEnv.unwrap ++ resumeEnv),
        profile = resolvedProfile,
        program = baseProgram,
        instructionsDir = instructionsDir
      )
      val sandboxIo = config.backend match
        case b: Backend.Bubblewrap => bubblewrap(session, b)

        case b: Backend.Seatbelt => seatbelt(session, b)
      sandboxIo.map(sandbox =>
        CommandWords(
          openerOutside(
            hostCommandsOutside(
              remoteOutside(
                scpOutside(
                  clipboardOutside(sharedMcpOutside(gitSshOutside(dirApprovalOutside(workerOutside(approvalOutside(sandbox))))))
                )
              )
            )
          )
            .map(_.unwrap)
        )
      )
    // For the programs outside the sandbox: agent-dir-approve, agent-host-command and
    // agent-worker-host.
    val hostDirApproveEnv = Env(
      project.map(p => SandboxEnvVar.Project.name -> p.toString).toMap ++
        Option.when(config.network == Network.Open)(SandboxEnvVar.OpenNetwork.name -> "1") ++
        remoteEnv.unwrap ++
        worker.fold(Map.empty[String, String])(w => Worker.sessionEnv(w.session).unwrap)
    )
    (config.resume, interactive) match
      case (Some(resumeSpec), true) =>
        SessionResume
          .sandboxSessionFile(config.sandboxHome, insideHome, Pid(pid))
          .use { sessionFile =>
            async[IO] {
              val cmd = buildCommand(sessionFile).await
              onceFileToConsume.traverse_(DirPolicy.consumeOnce).await
              progress(msg"Starts the sandbox (nono) and ${config.name} in it.").await
              // In `cwd`: on macOS, the install sandbox cannot read the directory that it started in.
              val status = Proc.foreground(os.proc(cmd.unwrap), cwd, env = hostDirApproveEnv).await
              removeInstructionsDir.await
              sessionFile.traverse_(sf => SessionResume.printResume(prefix, resumeSpec, sf.host)).await
              status.toExitCode
            }
          }
          .liftToScript
          .await

      case _ =>
        val cmd = buildCommand(None).liftToScript.await
        onceFileToConsume.traverse_(DirPolicy.consumeOnce).liftToScript.await
        progress(msg"Starts the sandbox (nono) and ${config.name} in it.").await
        // In `cwd`: on macOS, the install sandbox cannot read the directory that it started in.
        // The process stays (exec), thus the directory of the instructions stays until
        // the next start (`SessionInstructions.dir`).
        Proc.exec(cmd, Some(cwd), env = hostDirApproveEnv).await
  }
