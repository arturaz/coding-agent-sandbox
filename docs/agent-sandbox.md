# How the sandbox works

On Linux, `claude`, `codex` and `agy` run in a [bubblewrap](https://github.com/containers/bubblewrap)
sandbox. On a Mac, they run in nono with Seatbelt (see [macOS](#macos)). README.md
says how to install it. An agent can read and change your project. It cannot read the other files of
your home (ssh keys, the gh login, browser profiles, cloud credentials), and it cannot
push as you. A prompt injection (in a web page, an issue or a dependency) that tells
the agent to send such files somewhere thus finds nothing. Inside the sandbox,
[nono](https://github.com/nolabs-ai/nono) lets the agent reach only a list of network
domains.

The module `nix/module/` makes these commands for each agent (here for `claude`). It
does not need Home Manager. It has the settings `programs.agent-sandbox.*`, and its
result is one package with all the commands (`programs.agent-sandbox.package`):

- `nix/home-manager.nix` (the flake's `homeManagerModules.default`): the module for a
  Home Manager home. Set `programs.agent-sandbox.enable = true` and
  `programs.agent-sandbox.enabledAgents`.
- `nix/standalone.nix` (the flake's `lib.mkAgentSandbox` and `packages.default`): the
  package without Home Manager, for `nix profile install`. The flake's checks build
  it, so that the module does not come to need Home Manager.
- `nix/nixos.nix` (the flake's `nixosModules.default`): what NixOS needs (nix-ld).

The commands of each agent:

- `claude`: the agent in the sandbox. It reads and changes only the project, and
  reaches only the listed network domains. Use it for most work.
- `claude-mode [<mode>] [<flags>]`: the agent in another mode. Without a mode, the
  mode is `sandbox`. `claude-mode --help` tells the danger of each mode,
  what it can reach, when to use it and the flags that it takes
  (`Capabilities.summary` in `scala/mains/AgentMode.scala`).
  `claude-mode --details [<mode>] [<flags>]` shows the exact paths, domains
  and commands of a mode, from the settings of its sandbox (`accessOf` in
  `nix/module/sandbox.nix`). It also takes the options of a session (`--ro`,
  `--rw`, `--ssh-linux`, `--ssh-macos`, `--scp`, `--worker`), and shows what they
  add. The agent gets the same text at each start (see
  [What the agent knows of its mode](#what-the-agent-knows-of-its-mode)). Give the agent's own arguments after `--`
  (`claude-mode home -- --resume`). The modes:
  - `sandbox`: the same as `claude`.
  - `home`: the agent reads all of your home, except credentials, and sees the system
    as with `--system`. It changes nothing, and reaches only its own API (see
    [Your home](#your-home)).
  - `unsandboxed`: the agent without the sandbox. It starts only after you type
    `CONFIRM` (see [Without the sandbox](#without-the-sandbox)). Only `claude` and
    `codex` have it.
  - Your own modes (see [Your own modes](#your-own-modes)).

  A flag changes one capability of any mode (see [Flags](#flags)):
  - `--nix`: the Nix daemon: `nix build`, `nix develop`, `nix flake check` (see
    [The Nix daemon](#the-nix-daemon)).
  - `--open`: all of the network, for the login or a download from a domain that the
    list does not have (see [The network](#the-network)).
  - `--offline`: only the agent's API, as in the home mode. Not GitHub, npm, the Nix
    cache, the TCP servers or the shared MCP servers.
  - `--read-only`: the project, read-only. The agent reads it, and changes nothing.
  - `--system`: the agent can also see the system: `systemctl status`, `journalctl`,
    `ps` and other commands that only show. On Linux, it also reads `/var/log` (see
    [The system](#the-system)).

  For a review of code that you do not trust (a pull request of another person, a
  cloned repository), use `claude-mode --read-only --offline`. The agent cannot change
  the project, and all that it reads goes only to its vendor.
- `claude-move-settings`: moves the agent's settings from your home into the
  sandbox's home (see [Using it](#using-it)).

To see what an agent sees, run `agent-shell <agent>` in a project (for example,
`agent-shell claude`). It starts a shell in that agent's sandbox view, with the
programs of `programs.agent-sandbox.shellPackages` (for example, a file manager).
Pass `--mode <mode>` to enter another mode (`home`, or your own), the flags of
`claude-mode` to change a capability of it, and `--ro <dir>` or `--rw <dir>` to add
extra directories for that shell. `agent-shell` reads the agent's saved grants and pending one-shot grants,
without consuming the one-shot grants. The prompt of each shell starts with the name
of its sandbox (for example, `(agent-shell-claude-sandbox_system)`). Thus you see that you
are in the sandbox, and in which sandbox.

Claude Code and `agy` also show the sandbox mode and the profile in their status line
(`inside/status-line.sh`, set through `--settings` in `nix/module/agents.nix`). Each
command sets `AGENT_SANDBOX_MODE` (`sandbox`, a mode name, a mode name with its flags
such as `sandbox+open`, `unsandboxed`, or `external`).
For a profiled agent, it also sets `AGENT_SANDBOX_PROFILE`. The status line shows
`sandbox` in green, other modes and `outside sandbox` in yellow, and `UNSANDBOXED` in
red.

In interactive sessions of Claude Code and `agy`, the status line also writes the
session ID into `AGENT_SANDBOX_SESSION_FILE`. After the agent exits, the command reads
and validates that ID and prints a copy-pasteable resume command for the active
command, mode, profile, and extra directories (`SessionResume` in `agent-sandbox`).

`claude`, `agent-shell <agent>` and their modes (except `unsandboxed`) run `agent-sandbox`
(`scala/mains/AgentSandbox.scala`), which starts nono in bubblewrap, and
the program in nono. Both files have a list of what the sandbox shows. `claude-mode`
runs `agent-mode` (`scala/mains/AgentMode.scala`), which starts the
command of the mode.

These commands are subcommands of one Scala Native program of their own,
`agent-sandbox` (`scala/`, the flake's package `agent-sandbox`).

An agent runs outside agent-sandbox only when you start its `unsandboxed` mode and
type `CONFIRM`, or on a profile with `externallySandboxed = true` (see
[Profiles](#profiles)). The VS Code extension of Claude Code can run the agent in the
sandbox too:
set its setting `claudeCode.claudeProcessWrapper` to
`programs.agent-sandbox.claudeVscodeWrapper`. Without it, the extension runs the
agent outside the sandbox.

On NixOS, the agents' programs need nix-ld (`nix/nixos.nix`), because
they are generic Linux programs.

## What the agent sees

- **The project**, read-write: the root of the jj or git repository of the current
  directory. Outside a repository, the current directory. The command does not start in
  your home directory or above it, because then the project would be all of your home.
  `.git/config`, `.git/hooks` and `.vscode/` are read-only (see
  [What it can still do](#what-it-can-still-do)).
- **Its own home** (`programs.agent-sandbox.home` in `nix/module/default.nix`), in place of your
  home. The agents keep their logins, settings, history, installs and caches there. All
  the agents share this home. The agent cannot change its settings and instructions
  there (see [Fixed files](#fixed-files)). On Linux, each project has its own
  transcripts and memory of Claude Code (see [The state of each project](#the-state-of-each-project)).
- **The system**, read-only: `/usr`, `/etc`, `/nix` and the other system directories
  (`systemPaths` in `nix/module/sandbox-settings.nix`). The list has the
  directories of all Linux systems. A directory that your system does not have is
  empty in the sandbox. The sandbox does not show the Nix daemon's socket, thus
  `nix build` and the other Nix commands that need the store fail. The flag `--nix`
  gives them (see [The Nix daemon](#the-nix-daemon)). The sandbox turns on flakes and the
  `nix` command (`NIX_CONFIG` in `setEnv`,
  `nix/module/sandbox-settings.nix`), also when your `nix.conf` does not.
- **Some files of your home**, read-only: the programs of Home Manager
  (`~/.nix-profile`), and the settings of git, jj and nix. Not `~/.gitconfig`, which has
  the credential helpers.
- **Approved extra directories**, read-only or read-write: directories outside the
  project that you allow with `agent-request-dir`, with `--ro` / `--rw` on
  `<agent>-mode`, or in `programs.agent-sandbox.approvals.dirs.rules` (see
  [Approve a directory](#approve-a-directory)).
- **`~/.claude/ide`**, read-only, for `/ide` in VS Code (see [/ide](#ide)).
- **Some environment variables**: the list `keepEnv` in `nix/module/sandbox.nix`. The agent does
  not get D-Bus, the ssh agent, the keyring or the display. Thus it cannot start a
  program outside the sandbox through them. Also, Claude Code cannot paste images from
  the clipboard, except with `clipboardImages` (see
  [Images from the clipboard](#images-from-the-clipboard)).

The agent has its own process namespace and its own `/tmp`. It cannot see your other
processes. When the agent stops, all that it started (for example, a build server)
stops too.

On Linux, a seccomp filter (`nix/module/inside/seccomp.py`) also refuses two kinds of
system calls to the agent and to all that it starts:

- A new user namespace. In one, a program gets all capabilities, and can use parts of
  the kernel that a normal user cannot reach. Many bugs that make a user root start
  there. nono makes its own user namespace for the network, thus the filter starts
  in nono, just before the agent.
- Input into your terminal (`TIOCSTI`, `TIOCLINUX`). Your shell would read it after
  the agent stops, and run it outside the sandbox. Newer kernels refuse `TIOCSTI` to
  normal users already (`/proc/sys/dev/tty/legacy_tiocsti`).

Thus a sandbox in the sandbox that uses namespaces does not work. Codex starts with
`sandbox_mode="danger-full-access"` (`nix/module/agents.nix`), because its own
sandbox for its commands is bubblewrap. agy starts with
`enableTerminalSandbox = false` (`nix/module/agents.nix`), because its own
terminal sandbox uses namespaces on Linux. The `/sandbox` of Claude Code does not
work either. The agents' sandbox does that work.

32-bit programs (for example `/lib/ld-linux.so.2` on x86_64) do not run in the
sandbox on Linux. The filter of nono's network proxy refuses all system calls that
are not of the native architecture. Thus a program cannot use 32-bit network calls
to get past the proxy. A 32-bit program gets an error from its first system call,
and then usually crashes.

On macOS, there are no namespaces. The filter for the terminal is not there yet.

## The network

The agent has only its own loopback network, with no DNS. It reaches the internet only
through nono's proxy, and only over HTTP and HTTPS. The proxy allows only these
domains, each with a comment that says why:

- `programs.agent-sandbox.domains`: the domains of all agents, for the work on your
  projects. All agents work by the same rules. The presets add domains
  (`programs.agent-sandbox.presets.<name>`, `nix/module/presets.nix`):
  - On by default: `github` (git, and the flake inputs, which the Nix client fetches
    as it evaluates), `npm`, `nixCache` (the binary cache, and the global flake
    registry with the channels' tarballs, for names such as `nixpkgs#hello`) and
    `maven` (Maven Central and Scala's nightly repository).
  - Off by default: `nonoDocs` (nono's website) and `mill` (a tunnel to Maven
    Central for Mill's native launcher, see [Mill](#mill)).
- `agentDomains.<agent>` in `nix/module/sandbox-settings.nix`: the API, the
  renewal of the login and the updates of one
  agent. Thus an agent does not reach the API of another agent. `agent-shell <agent>`
  reaches only that agent's domains.

Each domain is a way for an agent to send data out, with a token of its own (for
example, a `git push` to a repository of someone else). Thus the lists have only what
the agents use, and each domain gets only the requests that the agents need (`allow`,
`readOnly` and `any` in `nix/module/lib.nix`). Use `any` (all methods, all
paths) only for a domain where the agent cannot send data to other persons:

- GitHub: read-only, and git's fetch. `git clone` and `git fetch` work, `git push`
  does not.
- npm: read-only, and its audit. `npm install` and `npm audit` work, `npm publish`
  does not.
- An agent's API: POST only to the paths of the model's requests, not to the paths that
  keep data for the key's owner (files, batches). Codex does not reach
  `api.openai.com` (only the ChatGPT plan).

When a request fails with HTTP status 403 from the proxy, add only that method and
path, with a comment that says why. To see which requests the proxy refused, run
`agent-denials` outside the sandbox. Each line has the time, the command (`claude`,
`agent-shell-claude`), the project, and the reason with the method, the path and the domain:

```
2026-11-25 17:04:27  claude  /home/you/work/project  endpoint rules denied POST /v1/sessions: no rule matched on api.anthropic.com:443
```

`agent-denials clear` hides the refused requests until now. After it, `agent-denials`
shows only the new ones. It does not delete the audit.

It reads nono's audit of each session (`nonoState` in `nix/module/sandbox.nix`). The
agents cannot read or change it. The audit does not tell which process of the agent
sent the request. Before each start, the sandbox removes the sessions that are older
than `keepDays` (`nix/module/sandbox.nix`). A mode with `--open` also
run in nono and have an audit, but there the proxy refuses no domain.

Some features of Claude Code need more requests: to `api.anthropic.com`, and for
`telemetry` to Datadog. The proxy refuses them, unless you turn on the feature's setting in `programs.agent-sandbox.claude`
(`claudeFeatures` in `sandbox-settings.nix` has the requests of each):

- `remoteControl`: Remote Control (`/remote-control`).
  - The session sends all of the conversation to claude.ai: your prompts, and the
    files, command output and secrets that the agent read.
  - A person with your claude.ai login (or a stolen login) can send prompts. The agent
    then runs commands in the project, and can push data out through the domains of
    the sandbox.
  - claude.ai keeps the session after it ends.
  - If your organization lets only trusted devices use Remote Control, Claude Code
    enrolls the machine as a trusted device. The sandbox's home keeps the device's
    token.
- `artifacts`: claude.ai's MCP server for artifacts (the Artifact tool).
  - The agent can put any data of the project into a page on claude.ai. A prompt
    injection (for example, text in a file or a web page) can tell it to do this.
  - A page is private at first, but you or the agent can share it. Then other people
    can read the data.
- `featureFlags`: the feature flags. Without them, Claude Code uses the default value of
  each flag.
  - Claude Code sends data about your account and the machine (account, organization,
    version, platform) to Anthropic.
  - Anthropic can change how Claude Code works, without an update that you install.
- `telemetry`: the events and metrics of its use.
  - The events and metrics go to Anthropic and to Datadog. Datadog is a third party.
  - The events can have the names of the tools, the models, errors and durations.

Without these settings, Claude Code sends data to Anthropic only in the model's
requests. Anthropic gets the conversation there anyway. Thus `featureFlags` and
`telemetry` add less risk than `remoteControl` and `artifacts`.

Antigravity CLI has a similar opt-in setting in `programs.agent-sandbox.agy`
(`agyFeatures` in `sandbox-settings.nix`):

- `remoteControl`: Antigravity CLI's Remote Control (`jetski-webchannel.googleapis.com`).
  - The session sends the full conversation to Google's webchannel: your prompts,
    files, command output, and secrets.
  - A person with your Google login can send prompts, and the agent runs commands in
    the project.

For these rules, nono decrypts the HTTPS traffic with a certificate authority of its
own, and sets `SSL_CERT_FILE`, `NODE_EXTRA_CA_CERTS` and `GIT_SSL_CAINFO` to it. Nix
reads `NIX_SSL_CERT_FILE` first, thus the sandbox does not keep that variable.

Java programs (coursier, scala-cli, Bloop, Metals) do not read `HTTPS_PROXY` or
`SSL_CERT_FILE`. Before the agent starts, `nix/module/inside/java-network.sh` gives them
nono's proxy, its user and password, and a truststore with nono's certificate
authority (through `JDK_JAVA_OPTIONS`, `CS_MAVEN_HOME` and `SCALA_CLI_CONFIG`).
Thus they download through the proxy in all modes, with the same domains as the
other programs.

scala-cli is a GraalVM native program. It does not read the argument file in
`JDK_JAVA_OPTIONS`, thus it shows the warning `Only java properties are supported in
JAVA_OPTS and JDK_JAVA_OPTIONS environment variables. Other options are ignored:
@<file>`. You can ignore the warning: scala-cli gets its properties from
`SCALA_CLI_CONFIG`.

### Mill

Mill 1.x starts with a native launcher (GraalVM). The launcher downloads Mill's daemon
with coursier before it starts a JVM. It reads the proxy from `CS_MAVEN_HOME`. But it
does not read `JDK_JAVA_OPTIONS` or `JAVA_OPTS`, and it ignores `-D` arguments. A
GraalVM program gets its trusted certificate authorities only from system properties
or from its build. Thus the launcher cannot trust nono's certificate authority, and
the download fails with `PKIX path building failed`. The daemon is a JVM: the launcher
gives it `JDK_JAVA_OPTIONS`, thus it downloads through the proxy as the other Java
programs do.

The preset `mill` (off by default) makes the download work. It adds
`repo1.maven.org` to `programs.agent-sandbox.tunnels`: nono's proxy does not decrypt
the HTTPS traffic to that domain (a tunnel). Thus the proxy cannot see the requests,
and the agent can send all requests to Maven Central, not only `GET` and `HEAD`.
Maven Central takes no uploads on `repo1.maven.org`. But a CDN that sends a request to
another site by its `Host` header would get the data. If you do not want a tunnel,
use Mill's JVM launcher in the sandbox: it reads `JDK_JAVA_OPTIONS`.

When the build sets `mill-jvm-version`, the launcher also downloads a JVM. That
download goes to other domains, which have no tunnel. Thus it fails in the sandbox.

The proxy refuses other domains (HTTP status 403), or first asks you (see
[Approve a domain](#approve-a-domain)). Thus Claude Code's WebFetch works only for
the listed sites and for the sites that you allow.

With nono, the agent can use TCP on its own loopback (for example, a server of a
test). That loopback is not the loopback of your machine.

To give one session all of the network, start the agent with the flag `--open`
(for example, `claude-mode --open`). The agent is still in the sandbox, and
still in nono, in the network of your machine. Thus the session has an audit too
(`agent-denials`). nono's proxy allows all domains there,
and nono does not limit the other connections (`--sandbox-policy external`). Programs
that do not use the proxy thus connect directly. `Network` in
`scala/mains/AgentSandbox.scala` says why nono does not limit the network there.

A login in the browser comes back to the agent on `localhost`. With nono's `isolate`,
your browser cannot reach the agent's loopback network. Thus `agent-open-url` opens
Claude Code's login with a page that shows a code (`loginCodePages` in
`sandbox-settings.nix`). Paste that code at Claude Code's "Paste code here" prompt.
Log in to Codex and agy with `--open` (`codex-mode --open`, `agy-mode --open`).

### Approve a domain

With `programs.agent-sandbox.approvals.enable` (`nix/module/approvals.nix`, on by
default), a request to a domain that is not listed does not fail at once. nono's
proxy holds it, and asks agent-approve (`scala/mains/AgentApprove.scala`) outside the
sandbox through nono's approval webhook. agent-approve shows a dialog, with the
command and the project.

- **HTTPS (port 443)**: nono decrypts the connection with its own CA, as for a domain
  with request rules, and asks about each request. The title has the method and the
  domain (`agy: POST play.google.com`), the text has the URL with its path and query.
  An answer for the session or "Always deny" covers this method on this domain: a
  `GET` that you allow does not let a `POST` through. "Always allow" covers the paths
  that you give (see below).
- **Another port**: nono does not decrypt the connection. It asks about the domain and
  the port (`agy connects to example.com:8443`), and an answer covers all connections
  to them. Plain HTTP (port 80) also asks only so, and then nono refuses the request:
  its proxy cannot ask about a request of plain HTTP.

The answers:

- **Deny** (the default): the request fails with HTTP status 403. The next request
  asks again.
- **Deny for this session**: all requests of the same scope fail, until the agent
  stops.
- **Always deny**: the same, also in all later sessions of this agent and profile, in
  all projects.
- **Allow for this session**: all requests of the same scope, until the agent stops.
- **Always allow**: the same, also in all later sessions of this agent and profile, in
  all projects. For an HTTPS request, a second window asks for the paths that the answer covers. It
  starts with the path of the request, without the query. `*` is any text in one
  segment, `**` is zero or more segments: `/v1/**` covers `/v1` and all paths under
  it, `/v1/*.json` covers `/v1/a.json`. The pattern must match the request. Cancel
  denies the request. On Linux, this window is zenity. On macOS, it is a dialog of
  osascript.

On macOS, the dialog is a window of osascript with a list of the answers. On Linux,
it is a notification with buttons (notify-send). Its text is escaped, because some
notification servers show HTML in it. Without a notification server, it denies.
Without an answer in `approvals.timeout` seconds, the proxy denies the request.

The domains that the settings list keep their own request rules, or their tunnel
without rules: they never ask. This needs a patch of nono
(`packages/nono/fallback-route.patch`): the sandbox adds an `allow_domain` entry `*`
with a rule that asks about each request (`fallback` in
`scala/mains/AgentSandbox.scala`). Without the patch, nono applies that entry to the
listed domains too, and a request that you allow still fails. The check
`nono-fallback` (`tests/nono-fallback.nix`) tests the patch.

Some programs do not trust nono's CA: they ignore `SSL_CERT_FILE` and the other
variables, or they pin their certificates. Such a program fails on a domain that is
not listed, also after you allow it. A listed domain without request rules still
works for it.

An allowed request goes out without request rules (`readOnly`, `allow`). Thus the
agent can send data with it. A prompt injection can make the agent ask for a domain
of an attacker. Allow only a request that you know, and that the work needs.

The home mode, the install sandbox, `--offline` and `--open` do not ask. agent-approve
listens on a socket of each session, in a directory that the agent cannot write
(`Approval` in `scala/mains/AgentSandbox.scala`). On Linux, the agent can connect to
the socket: then it can show a dialog, but the answer grants nothing.

#### Rules

Before the dialog, agent-approve applies the rules of the agent and profile
(`claude`, `claude-work`). They come from two places, with the same
form:

- The Nix settings: `programs.agent-sandbox.approvals.rules`.
- The file of the agent and profile in `approvals.saved`
  (`~/.local/state/agent-sandbox/approval-rules/<agent>-<profile>`), outside the
  sandbox. The answers "always" add a line to it. It is a file of this user on this
  machine: other machines do not get it. You can change it with an editor.

A rule allows or denies requests to one destination (`<host>:<port>`), for all
methods or one method, and for the paths of a pattern. The lines of the file:

```
allow example.com:443 GET /v1/**
deny example.com:443 POST
deny example.com:8443
```

The same rules in Nix:

```nix
programs.agent-sandbox.approvals.rules.claude-work = {
  "example.com:443" = {
    allow = [ { method = "GET"; path = "/v1/**"; } ];
    deny = [ { method = "POST"; } ];
  };
  "example.com:8443".deny = [ { } ];
};
```

The first rule covers the `GET` requests to the paths of its pattern, the second all
`POST` requests, the third all requests and connections to the port. A rule without a
method also covers the connections that the proxy does not decrypt. A deny rule wins
over an allow rule. The order of the rules has no effect. A request that no rule
covers shows the dialog. To forget an answer, remove its line: the next session asks
again.

nono applies an answer for the session to all paths of the method. Thus agent-approve
allows only the request, and nono asks again for the next request, when the rule
covers some paths only (not `/**`), or when a deny rule covers some paths of the
method. The same applies to the answer "Allow for this session". agent-approve then
applies the rules again, and the dialog does not show.

To keep the saved rules on all machines, run `agent-approvals` (or `agent-approvals
show`) outside the sandbox. It prints saved network, directory, and ssh rules as Nix,
grouped into active rules and rules superseded by Nix. Superseded rules include those
covered by `domains`, default `readOnly` paths, and `remoteSystemCommands`. A line
that is not a rule is a comment in the output. Copy the active rules into your
settings and apply them. Then run `agent-approvals cleanup` to remove superseded
rules from the saved files.

A domain in the rules stays not listed: the requests that its rules do not cover
show the dialog. A domain in `programs.agent-sandbox.domains` is listed: the proxy
lets through its requests without agent-approve, and a request that its rules do
not allow fails without a dialog.

### Approve a directory

Kernel sandboxes cannot add host directories to a process that already runs.
Instead, `agent-request-dir <ro|rw> <dir>` inside the sandbox asks
`agent-dir-approve` outside the sandbox (`programs.agent-sandbox.approvals.dirs.enable`,
on by default). After you approve the request, restart the session (for example,
with `--resume`). You do not need to switch your Nix settings.

The dialog shows the command, the access level (`read-only` or `READ-WRITE`), the
resolved directory path, and the project path. It gives five answers:

- **Deny** (the default): refuses this request only.
- **Always deny**: refuses this directory in all sessions of this agent and profile.
- **Allow next session**: allows the directory once on the next start in this
  project. The sandbox consumes this grant when the next session starts.
- **Allow for this project**: saves the grant for this agent, profile, and project.
- **Always allow**: saves the grant for all projects of this agent and profile.

The sandbox refuses sensitive paths without a dialog, and checks them again at
start:

- `/`, your home directory, and its parent directories (use `home` mode instead).
- Sandbox internals (`stateDir`, `home`, `profilesDir`, `projectStore`,
  `unsandboxedPrefix`).
- Paths in `programs.agent-sandbox.homeHidden` (credentials and shell histories).
  If you allow an ancestor directory read-only, paths in `homeHidden` stay hidden
  inside it.
- Paths already inside the project.
- For `rw`: system directories (`/etc`, `/usr`, `/nix`, ...), and parent directories
  of `homeHidden`, sandbox internals, or `readOnly`. Extra `rw` directories keep
  `.git/config`, `.git/hooks`, and `.vscode/` read-only.
- On macOS: `/private/tmp` and your `TMPDIR`.

Unlike URL approvals, `agent-request-dir` also runs with `--open`, with an
extra warning in the dialog. It is off in `home` mode, the install sandbox, and
shared MCP daemon sandboxes.

To allow an extra directory for one session from your shell, pass `--ro <dir>` or
`--rw <dir>` to `<agent>-mode` before `--` (for example,
`claude-mode sandbox --ro ~/work/shared -- --resume`). To declare permanent rules,
set `programs.agent-sandbox.approvals.dirs.rules`, or run `agent-approvals` outside
the sandbox to print saved permanent directory rules as Nix.

### Opening the login page

The agent cannot start your browser: the sandbox does not give it the display or
D-Bus. Thus its `xdg-open` (and `BROWSER`) sends the URL to `agent-open-url`.
`agent-open-url` runs outside the sandbox, and opens the URL with your `xdg-open`. It opens only a URL of
one of the agent's login pages (`loginPages` in `sandbox-settings.nix`). For other URLs,
it does not open them, and the agent gets the reason as an error. When you click the
login link in an agent, your browser thus opens the full URL. Each login page is a way
for the agent to send data out, in the URL, to the login of its vendor.

`Opener` in `scala/mains/AgentSandbox.scala` says how the URL gets out of
the sandbox. If a login link does not open, compare its URL with `loginPages`, add its
page, then switch to your new settings (for example, `home-manager switch`).

To always allow a domain, add it to `programs.agent-sandbox.domains` (for all agents),
or to `agentDomains.<agent>` in `sandbox-settings.nix`, then switch. The
definitions merge: a team's module can add domains, and the requests of one domain
join. For example:

```nix
# `coding-agent-sandbox`: this flake, as an input of yours.
{
  programs.agent-sandbox.domains."gitlab.example.com" =
    coding-agent-sandbox.lib.access.readOnly;
}
```

### TCP servers

A program that does not use HTTP (a database client, IRC, a game's server) cannot use
the proxy. For such a server, add `"<host>:<port>"` to `programs.agent-sandbox.tcp`,
with a comment that says why. Put an IPv6 address in brackets (`"[fd00::5]:5432"`).

The agent connects to `127.0.0.1:<localPort>`, not to the server's name. By default,
`localPort` is the server's port. It must be 1024 or more, and each server needs its
own.

```nix
tcp = {
  "db.lan:5432" = { };
  "irc.example.org:6697".localPort = 16697;
};
```

`agent-sandbox` forwards each port with socat, as it does for `/ide` (`Forwarding` in
`scala/mains/AgentSandbox.scala`). socat resolves the name and connects
outside the sandbox. nono's audit does not show these connections. In the
mode with `--open`, the agent connects to the server directly. There is no UDP.

nono comes from the flake's nixpkgs (`packages/nono/`). An update of the flake's
input updates it.

## Images from the clipboard

The agent does not get the display or the pasteboard, thus it cannot read the
clipboard. `programs.agent-sandbox.clipboardImages = true` gives it only the images of
the clipboard, so that you can paste a screenshot into Claude Code or agy (Ctrl+V on
Linux).

In the sandbox, the agent gets the commands with which the agents read an image
(`clipboardClient` in `nix/module/sandbox.nix`). They send the request to
`agent-clipboard-images`, which runs outside the sandbox. It never gives the text of
the clipboard. Thus the agent cannot read a password that you copied.
`Clipboard` in `scala/mains/AgentSandbox.scala` says how the request gets out of the
sandbox. The install sandbox does not get it.

- **Linux (Wayland).** The agent's `wl-paste` (`nix/module/inside/wl-paste.sh`) knows only
  the two commands with which Claude Code reads an image: `wl-paste --list-types` and
  `wl-paste --type image/<type>`. The agent's `xclip` (`nix/module/inside/xclip.sh`) knows
  only the two commands with which agy reads an image when `WAYLAND_DISPLAY` is unset:
  `xclip -selection clipboard -t TARGETS -o` and
  `xclip -selection clipboard -t image/<type> -o`. `agent-clipboard-images`
  (`nix/module/outside/clipboard-images-linux.sh`) runs your `wl-paste`, and gives only the
  types PNG, JPEG, WebP, GIF and BMP.
- **macOS.** Seatbelt keeps the agent from the pasteboard (`seatbeltRules` in
  `network.nix`). The agent's `osascript` (`nix/module/inside/osascript.sh`) runs only the two
  scripts with which Claude Code reads a PNG image, word for word. It runs no other
  AppleScript. `agent-clipboard-images` (`nix/module/outside/clipboard-images-macos.sh`) gets
  the image with pngpaste, as PNG. When an update of Claude Code changes its scripts,
  the paste fails. Then compare the scripts in `osascript.sh` with those of Claude
  Code.

The agent can read the image in the clipboard at any time, not only when you paste
it, and send it to its API. Thus do not copy an image with secrets while an agent
runs.

## Shared MCP servers

Some MCP servers (such as language servers) keep a workspace database or index. When
two coding agents run in the same project, each agent starts its own copy of the
server. Those copies lock each other's files and duplicate memory.

`programs.agent-sandbox.sharedMcp.<name>` (`nix/module/shared-mcp.nix`) runs one
Streamable HTTP MCP server for each project, in a peer sandbox of its own. All agents
in that project share it through `agent-mcp <name>`:

- **Peer sandbox:** The server runs inside `agent-sandbox`, with the project
  read-write and the listed network domains (`programs.agent-sandbox.domains` plus the
  server's own `domains`). It does not get the agents' API domains, host commands,
  clipboard access, or the user's home.
- **Lazy start and immediate stop:** The server starts when the first agent runs
  `agent-mcp <name>`. Each `agent-mcp` process holds a lease connection open to
  `agent-mcp-host`. When the last `agent-mcp` process exits, `agent-mcp-host` stops
  the server immediately with `SIGTERM`.
- **No fixed TCP ports:** Inside its sandbox, the server listens on `127.0.0.1` at the
  port in `AGENT_MCP_PORT`, with the project path in `AGENT_MCP_WORKSPACE`. `socat`
  exposes it on a Unix socket per workspace under `programs.agent-sandbox.stateDir`.
  Inside each agent's sandbox, `agent-mcp` forwards an ephemeral loopback port to that
  socket and bridges stdio to Streamable HTTP itself (`scala/lib/McpBridge.scala`).
  `proxy.log` in the server's state directory holds the bridge's log lines.
- **Outside the sandbox:** In an `externallySandboxed` profile or the `unsandboxed`
  mode, `agent-mcp <name>` connects to the same peer sandboxed server directly.
- **State directory:** Each server has one state directory for each project, under
  `shared-mcp/` in `programs.agent-sandbox.stateDir`. Its name has a hash of the server
  and the project path. The file `project` in it holds the project path. Run
  `agent-mcp --state-dir [<name>]` in a project to show the path of the directory.
  With Home Manager, the shell function `cd-shared-mcp [<name>]` goes to it (bash and
  zsh). Without a name, both use the only configured server.

## /ide

`/ide` connects Claude Code to the VS Code window of its terminal. To find the window,
Claude Code reads the lock files in `~/.claude/ide`. The VS Code extension writes one
lock file for each window, with the port of the window's server and its token.

- `~/.claude/ide` is read-only in the sandbox. Claude Code deletes a lock file when the
  process of its window does not exist. The sandbox has its own processes, so Claude
  Code would delete all of the lock files.
- With nono, the agent has its own loopback, so it cannot reach the port of VS Code.
  `agent-sandbox` thus forwards the port in `CLAUDE_CODE_SSE_PORT` (VS Code's terminal
  sets it) into the agent's loopback, through a Unix socket (`Forwarding` in
  `scala/mains/AgentSandbox.scala`). The agent reaches no other port of
  your machine. With `--open`, the agent reaches the port without
  this.

Thus, with nono, `/ide` works only from a terminal of VS Code.

On that port, the agent can open diffs that you accept, close tabs, and get the
diagnostics and the text that you select in that window. The extension's tool
`executeCode` runs Python in a Jupyter kernel outside the sandbox. It works only with
the Jupyter extension. Do not install it for nothing. Also, it
runs the code only after you accept it in VS Code.

## The system

The sandbox hides your processes, the network of the host and D-Bus. Thus in
`claude`, commands such as `systemctl status`, `journalctl -u caddy` and `ps` do not
work, or show only the sandbox. For work on the system (a service that fails, a full
disk), run `claude-mode --system` (also `codex-mode --system`, `agy-mode --system`).
The flag adds the system to any mode, for example `claude-mode --system --nix`.

In it, the commands of `nix/module/host-commands.nix` run outside the
sandbox, as you, but without sudo. On Linux, these are `systemctl`, `journalctl`,
`ps`, `ip`, `ss`, `df`, `findmnt`, `lsblk`, `free` and `uptime`. `systemctl` and
`journalctl` are the system's own, because they must match the running systemd. Each
Linux system keeps them in another directory. Thus `agent-host-command` runs the first
of a list that exists. For macOS, see [macOS](#macos). The agent types them as usual. Each
command in the sandbox sends its arguments to `agent-host-command`
(`scala/mains/AgentHostCommand.scala`) outside the sandbox. It runs the
command only if the command's rule in `host-commands.nix` allows the arguments, and
sends back the output and the exit status. Exit status 126 means that it refused the
command, and the output says why.

On Linux, a mode with `system = true` also mounts `/var/log` read-only
(`systemModePaths` in `nix/module/sandbox-settings.nix`). The sandbox runs as your
user, so files readable only by root stay unreadable. Normal `sandbox` mode hides
`/var/log`.

The rules use allowlists so the agent sees the system, but does not change it:

- Each rule lists the exact options (`options`, `valueOptions`) that the agent can
  give. Every other option fails, including getopt abbreviations, options that read or
  write a file (`journalctl --cursor-file`, `journalctl --file`, `ip -batch`,
  `findmnt --tab-file`), and options that connect to another machine or container
  (`systemctl --host`, `systemctl --machine`).
- `systemctl` runs only with the verbs that show (`status`, `show`, `cat`,
  `list-units`, ...). Not `start`, `stop`, `restart`, `suspend` or `reboot`: polkit
  lets you do some of them without a password, and thus the agent could too. Not
  `show-environment`: with `--user`, it can show session tokens. On macOS, the same
  rule applies to `launchctl` (`print`, `list`, ..., but not `kickstart`, `bootout` or
  `kill`) and to `diskutil` (`list` and `info`, but not `unmount` or `eject`).
- `ps` accepts only the listed options (with a dash). Its BSD option `e` shows the
  environment of your processes, which can have tokens. On macOS, `ps` omits `-e` and
  `-E`, which do the same.
- On macOS, `log` runs only with `show`, `stream` and `stats`, and only with the
  listed options: a word without a dash, `--archive` and `--file` name a log archive.

A command runs for at most `hostCommandTimeout` (`nix/module/sandbox.nix`), and
the agent gets at most `outputLimit` bytes of its output. Thus `journalctl -f` stops
after that time. To change the system, the agent tells you the command, and you run it
(for example, with `! sudo ...` in Claude Code).

With `programs.agent-sandbox.allowSuspend`, each sandbox (also
`claude` and the modes with `--open`) gets `systemctl suspend` on Linux or `pmset
sleepnow` on macOS in the same way. Give the agent work, and tell it to run that
command at the end. Without `--system`, `systemctl` accepts only bare `suspend`,
with no options and no other arguments. It cannot ignore a program that stops the
suspend (`--ignore-inhibitors`).

The output of a system command is text from outside the project (log lines, the
names of processes). A prompt injection in it can tell the agent to do things. In
a mode with `--system`, the agent can still do only what it can do without it, and
see more.

## Your home

For questions about your home ("what can I clean up in my home?"), run
`claude-mode home` (also `codex-mode home`, `agy-mode home`) in your home or in a
directory in it. It is the sandbox of `claude-mode --system`, with these differences:

- **Your home, read-only, at its path.** The agent has no project. Its `HOME` is
  `programs.agent-sandbox.home`, at its own path. It writes only there, in its `/tmp`, and in
  the agent's settings. To delete or move files, the agent tells you the commands, and
  you run them.
- **Not the credentials.** The paths in `programs.agent-sandbox.homeHidden` (its
  default list is in `nix/module/sandbox-settings.nix`) are empty in the sandbox (on macOS, the
  agent cannot read them): the ssh and GnuPG keys, the keyrings, the logins of the
  command-line tools and the clouds, the browser profiles, mail and the shell
  histories. Many of these files are not encrypted. Thus the agent cannot tell their
  size either. Also nono's audit is empty.
- **Only the agent's API.** The agent reaches only its own domains that do not send
  data to other persons (`homeDomains` in `nix/module/default.nix`). Not the
  domains of all agents (GitHub, npm, the Nix cache), not the claude.ai connectors
  (`sharingDomains`), not the features of `programs.agent-sandbox.claude`, and not the TCP
  servers (`tcp`).
- **No Nix daemon**, as in the mode `sandbox` (see [The Nix daemon](#the-nix-daemon)).
  `nix build` does not work, and the home mode does not take `--nix`.

All that the agent reads goes to the API of its vendor. A file of your home that
another person wrote (a download, a cloned repository) can have a prompt injection.
The agent can then send what it read only to its API. If you keep a credential at a
path that is not in `homeHidden`, add the path to `programs.agent-sandbox.homeHidden`.

## The Nix daemon

`nix build` does not build in the process of the `nix` command. It asks the Nix
daemon, which runs outside the sandbox, as root, with all of the network. Most builds
have no network, but a fixed-output derivation downloads a URL (each `fetchurl`).
On macOS, Nix builds without its own sandbox by default, thus each build has the
network. Thus an agent with the daemon can send the project to any server: it builds
a derivation that downloads a URL with the data in it. The request does not go
through nono's proxy, and `agent-denials` does not show it. Nix has no setting that
stops this.

Thus only a mode with `nix` (`programs.agent-sandbox.modes.<name>.nix`) or with the
flag `--nix` gets the daemon's socket. Use `--open --nix` for the old open-network
mode: the open network sends data anywhere already. In the other modes, bubblewrap shows the socket's directory
empty, and on macOS nono's profile does not let the agent connect to it. Wrappers
for the Nix commands (`nixDaemonCommands` in `nix/module/sandbox.nix`) also come
first in `PATH`. They exit with status 126 and tell the agent to start a session
with `--nix` instead. The Nix programs in the store still run.

For work on a Nix project, run `claude-mode --nix`. Its danger is `high`. The flag
works with other modes too, for example `claude-mode --system --nix`, but not with
the home mode or with `--offline`: they send data only to the agent's API, and a
build sends data anywhere.

### Private git repositories over ssh

A flake input `git+ssh://` (or `git@host:path`) needs ssh, a key and port 22. The
agent gets none of them. `programs.agent-sandbox.gitReadOnlyRepos` lists the
repositories that git in the sandbox can fetch, by `<host>/<path>`
(`nix/module/git-ssh.nix`):

```nix
programs.agent-sandbox.gitReadOnlyRepos."github.com/owner/repo.git" = { };
```

Only a session with the Nix daemon (`nix`, the flag `--nix`) gets them. Then
`nix eval` and `nix flake check` fetch these inputs. It works so:

1. git in the sandbox runs `agent-git-ssh` as its ssh (`GIT_SSH_COMMAND`, with
   `GIT_SSH_VARIANT=ssh`). It sends git's arguments to the socket `git-ssh.sock` in
   `$AGENT_SANDBOX_SOCKETS`.
2. Outside the sandbox, `agent-git-ssh-host` parses them. It refuses each ssh option
   other than `-p`, `-4`, `-6` and `-o SendEnv=GIT_PROTOCOL`. It refuses each command
   other than `git-upload-pack '<path>'` of a listed repository, with the user and the
   port of its settings. Thus the agent cannot push (`git-receive-pack`), run a
   command on the server, or run `ProxyCommand` on your machine.
3. Then it runs ssh with `BatchMode`, `StrictHostKeyChecking`, and no forwarding or
   local command. The connection on the socket becomes ssh's input and output, in
   both directions. ssh writes its messages to `git-ssh.log` in the state directory
   (`programs.agent-sandbox.stateDir`), never into git's data. The log also has each
   refused request.

Without `identityFile`, ssh uses your ssh settings and your ssh agent, as your own git
does. With `identityFile`, ssh uses only that key (`-F none`). Give it a key that
reads only these repositories, for example a deploy key. The key must be in a path of
`homeHidden`.

An agent with these repositories can read them, and can send data to their server in
the requests of a fetch. Thus list only repositories on a server that you trust.

## Flags

The flags `--nix`, `--offline`, `--open`, `--read-only` and `--system` of
`<agent>-mode` and `agent-shell` change one option of a mode
(`programs.agent-sandbox.flags`, `nix/module/modes.nix`). `--offline` and `--open` set `network`, `--read-only` sets
`files`. A mode with flags is a variant of the mode. The name of a variant is the name
of its mode with `+` and each added flag, for example `sandbox+open` (in
`AGENT_SANDBOX_MODE`). The name of its sandbox has `_` in place of `+`
(`claude-sandbox_open`, also in nono's audit and in the prompt of `agent-shell`). A
flag that the mode has already changes nothing: `claude-mode home --offline` is the
home mode. `--ro`, `--rw`, `--ssh-linux`, `--ssh-macos` and `--scp` are not flags
of a mode: they add a directory or a host to one session (see
[Approve a directory](#approve-a-directory),
[ssh to any host](#ssh-to-any-host) and
[scp to and from any host](#scp-to-and-from-any-host)). No flag of your settings can
have their names.

The rules between the options (`rules` in `nix/module/modes.nix`, see
[Your own modes](#your-own-modes)) decide which flags a mode takes. For example, the
home mode gets no Nix daemon, and `--offline` gets no Nix daemon. Two flags that set
one option in two ways (`--offline --open`) do not go together. Each rule has two
options. Thus the evaluation checks each flag and each pair of flags of each mode
(`modeFlags`), and not each set of flags. For a flag or a pair that the rules refuse,
`<agent>-mode` tells the rule. The rule of the mode `sandbox` applies only to the mode
itself, because `claude` starts it and not a variant. The line "Flags:" of
`<agent>-mode --help` shows the danger of each flag with each mode.

Your settings can add a flag. A flag sets one option of a mode (`files`, `network`,
`nix` or `system`) to a value that the sandbox knows already. For example, this flag
takes a mode with the open network back to the listed domains:

```nix
programs.agent-sandbox.flags.listed = {
  option = "network";
  value = "listed";
  gives = "only the listed domains.";
  note = "The agent cannot send the project to other servers.";
};
```

Then `claude-mode research --listed` works, and `--help`, Tab completion and the
rules know the flag. A flag cannot give or take `files = "home"`. A new value (a
network that the sandbox does not know) needs a change of agent-sandbox itself: the
sandbox and the danger in `<agent>-mode --help` depend on it.

Each mode has one command. Its settings are a base and a part for each value of each
option that the mode or one of its flags gives (`nix/lib/parts.nix`). Thus the number
of settings grows with the number of flags, and not with the number of their
combinations. `<agent>-mode` gives the command the flags in `AGENT_SANDBOX_FLAGS`.
The sandbox unsets the variable, and merges the base with the part of each value: the
objects merge, and the lists join. A value that two parts set is an error. A check of
the flake (`mode-flags`) compares the merged parts of each flag and each pair of flags
with the settings that the evaluation makes for that variant.

### What the agent knows of its mode

At each start, the sandbox gives the agent the lists of `<agent>-mode --details`
for its mode, flags and session options: the paths that it reads and writes, the
domains and their endpoints, the commands that run outside the sandbox, and the
other ways out, with the dialogs in which you can give it more (a domain, a
directory, an ssh command). Thus the agent knows what it can do, and what it can
ask for. `SessionInstructions` in agentsandbox.lib writes the text.

Each agent gets the text in its own way (`programs.agent-sandbox.agents.<agent>.sessionInstructions`):

- Claude Code: in its system prompt, with `--append-system-prompt`. A
  `--append-system-prompt` that you give comes after it.
- Codex: as developer instructions, with `-c developer_instructions=...`.
- agy: it has no flag for its system prompt. The sandbox writes the text into
  `AGENTS.md` in a directory of the session, and gives the directory with
  `--add-dir`. agy reads `AGENTS.md` of each directory of its workspace as a rule,
  which goes into its system prompt. On Linux, the directory is in
  `$XDG_RUNTIME_DIR/agent-sandbox/instructions/<pid>`, outside the agents' home, and
  the sandbox shows it read-only at `/run/agent-sandbox/instructions`. Thus no agent
  can change it. Without `XDG_RUNTIME_DIR`, agy does not get the text. On macOS,
  Seatbelt cannot show a directory at another path. Thus the directory is in the
  agents' home (`~/.cache/agent-sandbox/instructions/<pid>`), and an agent with the
  same home can change it.

The text is for one session. Thus two sessions in different modes do not share it.
`agent-shell` does not get it.

## Your own modes

`programs.agent-sandbox.modes` has the modes, by name (`nix/module/modes.nix`). The
modes `sandbox` (the agent's command alone) and `home` are the default. A new name adds a mode: `claude-mode <name>`. Change a mode only after
a switch of your settings: the evaluation then checks it. A mode is a set of
capabilities:

- `files`: `project` (the project, read-write), `project-read-only` (the project,
  read-only) or `home` (your home, read-only, as in [Your home](#your-home)). The flag
  `--read-only` sets `project-read-only`.
- `network`: `listed` (only the listed domains), `api` (only the agent's API, as in
  the home mode) or `open` (all of the network). The flags `--offline` and `--open`
  set `api` and `open`.
- `domains`: more domains for this mode only, as `programs.agent-sandbox.domains`.
- `system`: the commands that show the system (see [The system](#the-system)). The
  flag `--system` adds it.
- `ssh`: hosts on which the agent runs commands (see below).
- `nix`: the Nix daemon (see [The Nix daemon](#the-nix-daemon)). The flag `--nix`
  adds it.
- `use`: when to use the mode, for `--help`.

`<agent>-mode --help` shows the danger of each mode, from its capabilities
(`Capabilities` in `scala/mains/AgentMode.scala`): `high` with the open network,
with ssh or with the Nix daemon, `medium` with your home, else `low`. `--details <mode>` shows the exact
access. The evaluation refuses a mode that gives too much:

- The mode `sandbox` keeps the project and the listed network, without ssh and
  without the Nix daemon. `claude` and the VS Code extension start it. For more, make
  a mode of its own, or use a flag.
- A mode with `files = "home"` gets no other network: no `open`, no `domains`, no
  ssh, no Nix daemon. It reads all of your home, thus it sends data only to the agent's API.
- A mode with `network = "api"` gets no `domains`, no ssh and no Nix daemon. Each of
  them sends data to other servers than the agent's API.
- The name `unsandboxed` is for the mode without the sandbox.

### ssh to some hosts

With `ssh.<name>`, the agent runs `ssh <name> <command>` in the mode. ssh runs outside
the sandbox, as a command of `host-commands.nix` (`sshCommands`), thus the agent
cannot read the key:

- ssh uses only its own settings (`-F`, `sshConfig` in `host-commands.nix`): only the
  `key` of the host, not your ssh agent or your other keys, and not your
  `~/.ssh/config`. No password, no forwarding, no `ProxyCommand`.
- The agent cannot give ssh options. ssh reads options also after the host, and an
  option such as `-o ProxyCommand=...` runs a command on your machine. Thus a `--`
  comes after the host (`endOfOptions` of the rule), and all of the agent's arguments
  are the command on the host.
- The host key must be in your `~/.ssh/known_hosts`. ssh does not ask, and it does
  not add a key. Connect once with your own ssh first.
- As the other commands of `host-commands.nix`, the command has no input and no
  terminal. It runs for at most `hostCommandTimeout` (`nix/module/sandbox.nix`), and
  the agent gets at most `outputLimit` bytes of its output.

The agent runs any command on the host, as `user`. It can change or delete the data
there, and send the project to any server that the host reaches. Thus make a key for
each mode and host, without a passphrase, in a path of `homeHidden` (the evaluation
refuses a key in another path):

```
ssh-keygen -t ed25519 -N '' -C agent-sandbox-deploy-web -f ~/.ssh/agent-sandbox/deploy-web
```

On the host, give the key only what the agent needs. For example, a user of its own,
and `restrict` in its line of `authorized_keys`, or `command="..."` for only one
command:

```
restrict ssh-ed25519 AAAA... agent-sandbox-deploy-web
```

To stop the access, remove the key's line on the host.

### ssh to any host

For work on another machine (a server that fails, a full disk there), start a
session with `--ssh-linux <host>` or `--ssh-macos <host>` (repeat the flag for
more hosts). It needs no change on the host: ssh runs outside the sandbox with your
own ssh settings, keys and ssh agent. Give the flag before `--`, to `<agent>-mode` or
`agent-shell`:

```
claude-mode --ssh-linux web.example.com --ssh-macos build-mac -- --resume
```

In the session, the agent runs `ssh <host> <command> [<argument>...]`. The `ssh` in
the sandbox sends the words to `agent-host-command` (`remote` in
`scala/mains/AgentHostCommand.scala`) outside the sandbox, which decides:

1. A deny rule (see below) refuses the command.
2. A read-only command of the host's system runs without a question: the rules of the
   `--system` commands of that system (`remoteSystemCommands` in
   `nix/module/host-commands.nix`), with the program from the host's own PATH. Linux
   and macOS have their own rules, because an option can show other data on the other
   system (`ps -e` shows the environment of the processes on macOS).
3. An allow rule allows the command.
4. Else a dialog asks you (`programs.agent-sandbox.approvals.ssh.enable`, on by
   default). Without the dialog, the command fails.

ssh gets options that win over your ssh settings (`RemoteSsh.safeOptions` in
`scala/lib/RemoteSsh.scala`): no question (no password, and only a host key that your
`known_hosts` has), no forwarding, no tunnel, no command on your machine, no terminal
and no input. Thus there is no way from the host back to your machine. ssh gets the
host after `--`, and the agent cannot give ssh options. The host must be in the form of the flag:
a name, `<user>@<host>` or a host of your `~/.ssh/config`.

ssh gives the host one command line, and the shell of your user on the host reads it.
Thus `agent-host-command` puts the command and each argument in single quotes: the
shell runs the words as they are, and `$(...)`, backquotes, `;` and `>` in an argument
do nothing. The agent must give the command and each argument as a word of its own.
`ssh web 'systemctl status caddy'` fails, `ssh web systemctl status caddy` works.

Before the start, the sandbox runs a probe on each host. The probe changes nothing.
The start stops when:

- ssh fails: the host does not answer, its key is not in your `~/.ssh/known_hosts`, or
  your key or ssh agent cannot log in. Connect once with your own ssh first.
- the shell of your user on the host is not a POSIX shell (fish, csh, the shell of a
  device). Such a shell does not read single quotes as sh does.
- the host has another system than the flag (`uname -s` is not `Linux` or `Darwin`).

The flags do not work in the home mode or with `--offline`: the agent then sends data
only to its API, and a command on a host can send data anywhere. The mode's own `ssh`
hosts (see above) still work in the same session.

The dialog shows the host and the command. It gives six answers:

- **Deny** (the default): refuses this command only.
- **Deny for this session**: refuses this command on this host until the session
  ends.
- **Always deny**: refuses this command on this host in all sessions of this agent and
  profile.
- **Allow once**: runs this command only.
- **Allow for this session**: runs this command on this host until the session ends.
- **Always allow**: asks for a rule, and then saves it for all sessions of this agent
  and profile. The rule starts as the host, the command and its arguments. You can
  change an argument to `*` (any one word), the last arguments to `**` (any words), and
  the host to `*` (all hosts). A rule that does not cover the agent's command is not
  saved, and the command does not run.

An allowed command runs as your user on the host. It can change the host or send its
data to other servers. Thus allow only a command that you know.

The answers "always" go into a file of the agent and profile
(`programs.agent-sandbox.approvals.ssh.saved`), one rule as JSON on each line. Rules
in Nix have the same form:

```nix
programs.agent-sandbox.approvals.ssh.rules.claude-work = {
  "*".allow = [ [ "docker" "logs" "--tail" "*" "*" ] ];
  "web.example.com".deny = [ [ "sudo" "**" ] ];
};
```

Each rule is a list of words: the command (a name, not a wildcard), then its
arguments. A deny rule wins over an allow rule and over a read-only command.
`agent-approvals` prints the saved rules as Nix for this option.

### scp to and from any host

To copy files between the sandbox and another machine, start a session with
`--scp <host>` (repeat the flag for more hosts). `--ssh-linux <host>` and
`--ssh-macos <host>` also give scp to their host. As with ssh, it needs no change on
the host, and the flags do not work in the home mode, with `--offline` or without the
sandbox.

In the session, the agent runs `scp [-r] [-p] <source> <target>`. One of the two is a
local path, and the other is `<host>:<path>` of a host of the session. `-r` copies a
directory, and `-p` keeps the times and the mode of the files. Other options, a copy
from a host to a host and a copy between two local paths fail. A remote path is `~`,
a path in the home of your user on the host, or an absolute path. It has no glob
character, no `..` part and no `~<user>`.

The `scp` in the sandbox (`scala/mains/AgentScp.scala`) runs OpenSSH's scp with SFTP
in the sandbox. Thus scp reads and writes the local files in the sandbox, and the
sandbox decides which local files it can read and write. No file goes into a temporary
directory. scp's connection to the host goes through a socket to `agent-host-command`
outside the sandbox (`scp` in `scala/mains/AgentHostCommand.scala`), which decides:

1. A deny rule (`programs.agent-sandbox.approvals.scp.rules`) refuses the copy.
2. An allow rule allows the copy.
3. Else the dialog of ssh asks you (`programs.agent-sandbox.approvals.ssh.enable`).
   Without the dialog, the copy fails.

After that, `agent-host-command` starts the SFTP server of the host
(`ssh -s <host> sftp`, with the options of ssh above), and examines each packet
between scp and the server (`scala/lib/SftpFilter.scala`). It lets through only the
packets of this copy:

- The server resolves the remote path first (`REALPATH`), and the filter resolves
  each path of a request in the same way. Thus a link on the host cannot point the
  copy at another file. A path with a `..` part fails.
- A download only reads: it opens files to read them, and with `-r` it reads the
  directories in the remote path.
- An upload only writes the file with the local name (into a directory) or the remote
  path itself. With `-r` it also makes directories in it. With `-p` it sets the mode
  and the times of the files that it wrote.
- Removal, rename, links, `SETSTAT` and the extensions of the server always fail.

Before the start, the sandbox checks the SFTP server of each host. For a host of
`--scp`, the start stops when the check fails. For a host of `--ssh-linux` or
`--ssh-macos`, it shows a warning, and the session has no scp to that host.

The dialog shows the direction, the host, `-r`, the local path and the remote path.
It gives the six answers of ssh. For **Always allow**, the rule starts as the host,
`upload` or `download`, `-r` (when the copy has it), the local path and the remote
path. You can change a part of a path to `*` (any text in that part) or `**` (zero or
more parts), and the host to `*`. A rule with `-r` also covers a copy without `-r`.
The answers "always" go into a file of the agent and profile
(`programs.agent-sandbox.approvals.scp.saved`). Rules in Nix have the same form:

```nix
programs.agent-sandbox.approvals.scp.rules.claude-work = {
  "web.example.com".allow = [
    {
      direction = "download";
      recursive = true;
      local = "/home/me/project/**";
      remote = "/var/log/nginx";
    }
  ];
  "*".deny = [ { direction = "upload"; local = "/**"; remote = "/etc/**"; } ];
};
```

An upload can change the files of your user on the host, and a download brings data
from the host into the sandbox. Thus allow only a copy that you know.

## Without the sandbox

`claude-mode unsandboxed` (also `codex-mode unsandboxed`) runs the agent as you, with all of
your files, the network, D-Bus, the display and the ssh agent. First, it shows these
risks. It starts the agent only when you type `CONFIRM` on a terminal
(`scala/mains/AgentUnsandboxed.scala`). A prompt injection can then make
the agent do all that you can do. Use it only when no sandboxed command can do the
work.

The agent has its own install, in `programs.agent-sandbox.unsandboxedPrefix`
(`nix/module/default.nix`). It installs itself there with npm on the first
use, and updates itself there. It does not use the install in `programs.agent-sandbox.home`: an
agent in the sandbox can change that install and its settings (for example, add a
hook). Then that code would run without the sandbox.

For the same reason, it keeps its settings and its login in your home (`~/.claude`),
where no sandbox can write. Thus you log in one more time.

But the project's settings are the same in both. An agent in the sandbox can add a
hook or an MCP server to `.claude/settings.local.json` or `.mcp.json`, and the
agent without the sandbox would run it. `settings.local.json` is in `.gitignore`,
thus the diff does not show it. Before the question, the mode thus shows each field
of the project's settings that is set and that is not on a list of safe fields
(`agents.<name>.safeProjectSettings` in `nix/module/agents.nix`). A safe field
cannot run a command, load code, or let the agent do more without a question: for
example the model, the theme, and the rules of `permissions.deny`. All other fields
show: the hooks, the MCP servers, `env`, the plugins, the rules that allow, and each
field that is not on the list. All fields of `.mcp.json` show. Examine them before
you type `CONFIRM`.

The list holds the safe fields, not the fields with commands, because each release
of Claude Code can add a field that runs a command (for example `fileSuggestion`).
A list of the fields with commands would let a new one pass silently. With the list
of safe fields, a new field shows, also when it is safe. If a safe field shows,
add it to the list.

To remove the mode, set `programs.agent-sandbox.allowUnsandboxed = false`, and switch.
agy does not have this mode: its installer always installs into
`~/.local`, not into a directory of its own. An `agy` in `~/.local/bin` can come
before the sandbox's `agy` in PATH. Then `agy` alone starts without the sandbox.
`agy-mode --help` and `agy-mode unsandboxed` tell the reason too.

## What it can still do

- **Change the project.** Examine the changes before you run them outside the sandbox
  (for example, `./deploy`, `./test` or a build script). An agent can put code into any
  file of the project. `.git/config` and `.git/hooks` are read-only, because git runs
  the commands in them without showing them in a diff. jj keeps the settings of a
  repository outside of it. `.vscode/` is read-only too, also when it does not exist
  (`projectFixedDirs` in `nix/module/sandbox-settings.nix`): VS Code runs the tasks
  in it when it opens the folder, and its extensions run the programs in its
  settings. On Linux, the sandbox makes a `.vscode/` that does not exist, and removes
  it after the agent stops if it is still empty. To change a file in `.vscode/`, edit
  it outside the sandbox.
- **Send data out through some ways.** The request rules of the presets refuse the
  uploads: no `git push`, no change through GitHub's API, no `npm publish`, also with
  a token of the agent's own. These ways stay:
  - A domain that you add with `any`, or with an upload request.
  - A domain in `tunnels` (for example, with the preset `mill`). The proxy does not
    see its requests.
  - A TCP server in `tcp`. It gets all that the agent sends to it.
  - The Nix daemon, in a mode with `nix`. It builds outside the sandbox, and a build
    can get any URL (see [The Nix daemon](#the-nix-daemon)).
  - A domain that you allow in a dialog, for the session or always (see
    [Approve a domain](#approve-a-domain)).
  - A mode with `--open`. There, the agent can send data anywhere.

  Do not keep a plaintext secret in a project.
- **Make commits.** It cannot push, because it has no credentials. You push.
- **Change the rest of its home.** The agents' home is the same for all projects.
  Thus a prompt injection in one project can leave a change there that has an effect in
  the later sessions of all projects. The [fixed files](#fixed-files) stop this for the
  settings and the instructions. For some of the others, the sandbox shows the
  [changes since the last start](#changes-since-the-last-start) (marked *shown*). It
  does not stop:
  - The MCP servers in `~/.claude.json` (*shown*). Claude Code starts their commands in
    each session. Claude Code writes this file all the time, thus it cannot be
    read-only.
  - The skills, the subagents, the commands and the output styles (`~/.claude/skills`,
    `~/.claude/agents`, `~/.codex/skills`, *shown*), and the plugins' marketplaces
    (*shown*). A plugin starts only when the settings turn it on, and they are fixed.
  - Codex's `~/.codex/config.toml` (its MCP servers and its `notify` command, *shown*).
    Codex writes into it when you trust a project.
  - The other files of agy's install, in `~/.gemini/antigravity-cli/`. The
    [installs](#installs-and-updates) in `~/.local` are read-only.

  - Codex's sessions and memories, agy's conversations, and Claude Code's
    `history.jsonl` (your prompts of all projects). On macOS, also the copies of the
    files that Claude Code changed, its lists, plans and pasted text (see
    [The state of each project](#the-state-of-each-project)). Each project of a
    session can read these.

  Examine these files outside the sandbox when an agent read data that you do not
  trust.

### Changes since the last start

Before an agent starts, the sandbox compares the files of `agents.<name>.watched`
(`nix/module/agents.nix`) with their state at its last start
(`~/.local/state/agent-sandbox/watched/`, outside the agents' home): the MCP servers
in `~/.claude.json`, the skills, subagents, commands and output styles, the
marketplaces of the plugins, Codex's `config.toml`, and agy's settings (its title
command and its permissions), MCP servers, hooks, skills, workflows and plugins. It compares the values of
the JSON files, the SHA-256 of each other file, and the target of each link. If
something changed, it shows what changed, and asks whether to start the agent. For a
file with one old line and one new line, it shows the file (`~`), what changed, and the
two lines (`before`, `after`). For a link, the end that the two targets share is on a
line of its own (`…`). For other files, it shows each line that went away (`-`) and came (`+`). Paths
in the Nix store show only the start of their hash.
For a directory in `watched.summarized`, it shows the directory's message once (`~`),
and then a short line for each file: `changed`, `new` or `removed`, and its path in the
directory, without the hashes. Claude Code downloads the skills of the user's
claude.ai organization into `~/.claude/skills/synced`, thus that directory changes
without an agent. But each session reads these skills as instructions, and an agent
can change them too. Thus the sandbox still shows each file and asks.
The sandbox skips files in `watched.ignore` (such as `.last-complete-round`). For JSON
files in `watched.ignoreJson` (such as `manifest.json`), the sandbox skips only the
listed fields. It still compares every other field, and hashes the file when it is not
valid JSON.
A change that you did not make came from an agent in the sandbox, maybe from a prompt
injection in another project.

A file that Home Manager puts into the agents' home is a link to the Nix store. Each
new generation changes the target of the link. A target in the Nix store alone is not
a reason to trust the link: an agent can point it to another file of the store, and
an agent with the Nix daemon can add any file to the store. Thus the sandbox compares
the link with `programs.agent-sandbox.trustedLinks`: a directory with the same paths
as your home, which the agents cannot change. The Home Manager module sets it to the
files of the current generation. When the link and the same path in that directory
both point to one file in the Nix store, the sandbox records the path in that
directory, not the target. Thus a new generation causes no question, but a link that
an agent pointed to another file does. The first start after you set the option shows
these links once.

If you type `n`, the agent does not start, and the next start asks again. Examine the
files outside the sandbox first. In an editor (no terminal), the sandbox shows a
warning, and the agent starts. The next start on a terminal asks.

A change that the agent makes in a session shows at the next start, in any project.
Changes that you make yourself (for example, a new skill) show too, once.

#### Review the changes

If you type `d`, the sandbox runs `programs.agent-sandbox.reviewCommand` (jjui by
default), and then asks again. The command shows the content of the changes, not only
the names of the files. It runs outside the sandbox, in a jj repository of the states
that you accepted (`~/.local/state/agent-sandbox/watched/<agent>/`):

- `home/` has a copy of the watched files and directories, and `values.txt` the
  watched values of the JSON files. The repository has only these values, not all of
  the JSON file: `~/.claude.json` also has data of your account.
- `@-` is the state at the last start that you accepted, and `@` the state now. Each
  `y` commits `@`, thus the repository keeps the history of all accepted states.
- The first start with the review takes the state as its base, without a question.
  If the state changed before that start, the review shows each file as new.

The review does not trust the files of the agent:

- jj and the command get a fixed configuration of jj (`JJ_CONFIG`), not yours. Thus
  your `fix` tools and aliases do not run on these files.
- jj takes also the files that a `.gitignore` of the agent would hide. If jj does not
  take a file, the sandbox gives a warning. The list of the changes shows all files,
  because it comes from the SHA-256 of each file, not from jj.
- If the review fails, the sandbox gives a warning, and asks without `d`.

### The state of each project

On Linux, each project has its own copy of the directories in
`agents.<name>.projectState` (`nix/module/agents.nix`): Claude Code's transcripts
and memory (`~/.claude/projects`), the copies of the files that it changed, its
lists, plans, shell state, pasted text and logs. The copies are in
`~/.local/share/agent-sandbox/projects/<the project>/` (`projectStore`), outside
the agents' home. bubblewrap mounts the project's copy over each directory. Thus a
session cannot read the transcripts of another project, nor change its memory. Other
projects' memory goes into the context of their sessions, thus a change there would
take a prompt injection from one project into another.

The project is the root of the jj or git repository. At the first start in a
project, its transcripts and memory move from the shared `~/.claude/projects` into its
copy. The other directories start empty: their files have no project in their names.
The old files stay in the agents' home, hidden from the sessions in a project.

These stay shared:

- `~/.claude/history.jsonl`, the prompts of all projects. Claude Code checks that it is
  a plain file that nothing replaced, thus a copy for each project mounted over it
  would not work.
- Codex's sessions and memories. Codex keeps an index of them in its SQLite
  databases, which would not agree with a copy for each project.
- On macOS, the directories other than `~/.claude/projects` (see below).

#### On macOS

Seatbelt cannot show a directory at the path of another, thus there is no copy for
each project. All projects use the same directories in the agents' home. But in
`~/.claude/projects`, each entry has the path of its project as its name. Thus before
each start, the sandbox writes nono's profile with a Seatbelt rule for the project
(`ownProjectRules` in `scala/mains/AgentSandbox.scala`). The rule refuses the entries
of the other projects: the session cannot read them, change them or make them. It
reads and changes only the entry of its own project. It still sees the names of the
entries, thus the paths of the other projects. Each project has its own profile, in
a directory of nono's `profiles` (`profileInHome`).

The other directories of `projectState` stay shared: the names of their files have no
project. A session can read the copies of the files that other projects changed,
their lists, plans and pasted text. A Claude Code feature that reads the transcripts
of all projects (for example, `/resume` for all projects) sees only the project's own.

If the path of the project is too long for the name of its entry, the sandbox shows a
warning, and that session reads all entries.

### Fixed files

The agent cannot change the files in `agents.<name>.fixedFiles`
(`nix/module/agents.nix`), in the agents' home: the settings of Claude Code (with its
hooks, its status line and `apiKeyHelper`, which are commands), and the instructions
of all projects (`CLAUDE.md`, `AGENTS.md`, `GEMINI.md`). Before the start, the sandbox
makes each file that does not exist. Thus the agent cannot make it either. On Linux,
bubblewrap shows them read-only. On macOS, nono's profile refuses changes to them. The
agent also cannot rename the directories that have them (for example, `~/.claude`).

To change one, edit it outside the sandbox, in `programs.agent-sandbox.home`. In
the agent, a change to its settings (for example, with `/config`) fails.

The sandbox does not start when a fixed file is a link (a symbolic link, or a file
with two names). Through the other name, the agent could change it. Replace the
link with a copy of its text.

## Using it

Run `claude`, `codex` or `agy` in a project, as before. The first time, the sandbox
installs each one into the sandbox's home (see [Installs and updates](#installs-and-updates)).
While the sandbox starts, dim lines on the terminal say what it does (only on a
terminal, not in an editor).

Your home has the settings, logins, history and memory of the agents. To keep them,
stop all sessions of the agent. Then run its `-move-settings` command (for example,
`claude-move-settings`). It moves them into `programs.agent-sandbox.home`, and no copy stays in
your home. `--dry-run` shows what it would move. If something is in both homes, it
moves nothing. `--replace` then replaces the copy in the sandbox's home with yours.
Settings that point to files in your home do not work in the sandbox.

Without the settings of your home, the agent asks you to log in again (see
[The network](#the-network) for how).

To install a program for the agents (for example, `metals-mcp` for a Scala project), install
it in the sandbox's home. `npm install --global` does not work in the sandbox: its
directories are the [installs](#installs-and-updates), which are read-only. To
install a program from a domain that the list does not have, run
`agent-shell claude --open` in a terminal, and install it there (for
example, `cs install metals-mcp`). Then restart the agent.

To start again from an empty home, stop all agents and delete `programs.agent-sandbox.home`.

### Installs and updates

All sessions of all projects run the agents' programs from their installs in the
agents' home (`installs` in `nix/module/sandbox-settings.nix`: npm's
`~/.local/lib/node_modules` and `~/.local/bin`). If an agent could change them, a
prompt injection in one project could change the agent of all later sessions. Thus
the installs are read-only in all sessions, also in `agent-shell <agent>`.

Only the install sandbox (`<agent>-install`, `Access.Update` in
`scala/mains/AgentSandbox.scala`) writes them. It has no project and none of your
files, and it reaches only npm's registry and the agent's own domains. Before the
agent starts, the sandbox:

1. Installs the agent in the install sandbox, if it is not installed.
2. Else, at the first start of the day on a terminal, asks the install sandbox for the
   installed and the latest version (`npm view` for Claude Code and Codex, Google's
   release manifest for agy). If they are not the same, it asks you whether to update
   the agent. If you type `y`, it updates the agent in the install sandbox, then
   starts it.

After a no, it asks again the next day. In an editor (no terminal), it does not ask.
The next start on a terminal asks. The time of the last look is in
`~/.local/state/agent-sandbox/update-checked/`, outside the agents' home.

The agents' own updates are off in the sandbox (`DISABLE_AUTOUPDATER` for Claude Code,
`check_for_update_on_startup` for Codex, `nix/module/agents.nix`). They would fail.
The `unsandboxed` mode keeps them, because its install is not in the agents' home.

agy's own update in the background fails in the sandbox, because `~/.local/bin` is
read-only. Google's manifest has only the latest release, thus an update of agy always
installs the latest (`nix/lib/agy-install.sh`).

An update from the vendor's npm package still comes in as before: the install
sandbox runs the package's install scripts.

## macOS

macOS does not have bubblewrap. There, `agent-sandbox` runs the agent in nono alone,
and nono uses Seatbelt, the sandbox of macOS (`Backend.Seatbelt` in
`scala/mains/AgentSandbox.scala`). nono's base profile refuses all access
that a rule does not give. The profile of the agents is `darwinProfile` in
`nix/module/network.nix`. The network rules (the domains, the requests,
`agent-denials`) are the same as on Linux.

The differences from Linux:

- **The home.** Seatbelt cannot show a directory at another path. Thus the agent's
  `HOME` is `programs.agent-sandbox.home`, at its own path. The paths of your home that the agent
  reads (`readOnly`) are links in that home, to your files.
  A Java program finds its home in the user database, not in `HOME`. Thus the JVM
  programs get the agent's home in `JDK_JAVA_OPTIONS` (nono removes
  `JAVA_TOOL_OPTIONS`), and scala-cli (a GraalVM native program) gets its directories
  in `SCALA_CLI_*` and `COURSIER_*` (`nix/module/sandbox-settings.nix`).
- **The project's `.git`.** Seatbelt rules (`seatbeltRules` in `network.nix`) keep
  `.git/config` and `.git/hooks` read-only in every directory. The agent also cannot
  rename or delete a `.git` directory.
- **The temporary files.** The agent cannot write to `/tmp` or to your `TMPDIR`, and it
  cannot read the files in them (`seatbeltRules` in `network.nix`). Its `TMPDIR` is in
  its home. A program that writes to `/tmp` directly fails. Claude Code gets
  `CLAUDE_CODE_TMPDIR` for this (`nix/module/sandbox-settings.nix`). zsh writes its
  here-documents (`<<EOF`) to `/tmp`, thus they fail.
- **The processes.** The agent has no process namespace of its own. Seatbelt lets it
  signal and inspect only the processes of its sandbox. It cannot list the processes
  or read their command lines (`seatbeltRules`), thus `ps` and `pgrep` do not work.
  From a PID, it can get the name of that process. What it starts in the background
  does not stop when the agent stops.
- **Other programs.** The agent cannot use LaunchServices (`open -a`), the clipboard or
  Apple events (`osascript`). Thus it cannot start a program outside the sandbox through
  them. Its `open` (and `xdg-open`) sends a URL to `agent-open-url`, as on Linux.
  `agent-open-url` opens it with your `open`. With `clipboardImages`, it gets only the
  images of the clipboard (see [Images from the clipboard](#images-from-the-clipboard)).
- **The network.** There is no network namespace. Seatbelt lets the agent connect only
  to nono's proxy and to the forwarded ports (`--open-port`). Thus a test server on
  `127.0.0.1` does not work. For each server in `tcp`, socat listens on your
  `127.0.0.1:<localPort>`, outside the sandbox. Your other programs can connect to it
  too. A mode with `--open` has the same Seatbelt rule.
- **Java.** Seatbelt refuses Java's connection to the proxy at `127.0.0.1` (Java
  uses an IPv6 socket for it). Thus agent-sandbox gives nono's proxy a free port,
  and socat outside the sandbox forwards that port from `::1` to `127.0.0.1`.
  `nix/module/inside/java-network.sh` then gives Java programs the proxy at `::1`.
  scala-cli writes the script that starts Bloop into your temporary directory of
  macOS, not into `TMPDIR`. A Seatbelt rule (`seatbeltRules` in `network.nix`)
  lets the agent use only files with that script's name there.
- **The system.** A mode with `--system` runs the commands of macOS (`darwin` in
  `nix/module/host-commands.nix`): `launchctl`, `log`, `ps`, `lsof`,
  `netstat`, `ifconfig`, `df`, `diskutil`, `vm_stat`, `uptime`, `sw_vers`. With
  `programs.agent-sandbox.allowSuspend`, each sandbox also gets `pmset sleepnow`.

macOS has many system services, and nono's documents do not say what each Seatbelt
rule gives. Before you trust the sandbox on a Mac, do the checks in
[verify-macos.md](verify-macos.md).

## Profiles

Use `programs.agent-sandbox.profiles` (`nix/module/profiles.nix`) to run one agent with
more than one login (for example, a personal account and a work account):

```nix
programs.agent-sandbox.profiles.claude = {
  personal.default = true;
  work = { };
};
```

Each profile gets its own commands (`claude-personal`, `claude-personal-mode`,
`claude-personal-move-settings`, and the same for `work`, except for a profile with
`externallySandboxed`, see below) and its own directories:

- **Its own sandbox home** under `programs.agent-sandbox.profilesDir`
  (`<agent>-<profile>/home`). One profile cannot read the login, settings or history of
  another profile.
- **Its own project state** on Linux (`<agent>-<profile>/projects`). Transcripts and
  memory stay separate between profiles.
- **Its own watched state and update stamp** in `programs.agent-sandbox.stateDir`.
- **Its own config directory outside the sandbox** in `unsandboxed` mode:
  `CLAUDE_CONFIG_DIR` (`~/.claude-<profile>`) for Claude Code, and `CODEX_HOME`
  (`~/.codex-<profile>`) for Codex (`unsandboxedConfigEnv` in `nix/module/agents.nix`).
  The `home` mode hides each profile's credentials file in your home.

Set `default = true` on one profile per agent. The plain commands (`claude`,
`claude-mode`, `claude-move-settings`) and `claudeVscodeWrapper` use that profile.

Set `externallySandboxed = true` on a profile when a sandbox outside agent-sandbox
already contains it (for example, an organization's managed settings that turn on
Claude Code's own bubblewrap sandbox). That profile's command (`claude-work`, and
`claude` plus `claudeVscodeWrapper` if it is the default profile) starts the agent
directly from its unsandboxed install (`programs.agent-sandbox.unsandboxedPrefix`)
with its profile config directory, without `CONFIRM`. It resolves symlinked `PATH`
entries (such as `~/.nix-profile/bin` into `/nix/store/.../bin`). Thus the outside
sandbox finds those tools even when it hides symlink intermediates. It writes one line
to stderr before the agent starts, and the status line shows `externally sandboxed`.
The profile has no `-mode` and no `-move-settings` command (`claude-work-mode` does not
exist): the modes of agent-sandbox do not work in the outside sandbox, and the profile
does not use the sandbox's home. Thus a summarizer entry for it has no mode. This
requires an agent with an `unsandboxed` program and
`programs.agent-sandbox.allowUnsandboxed = true`.

Set `instructions` on such a profile to give the agent the rules of the outside
sandbox at each start, for example the commands that the outside sandbox refuses. The
command gives the text to the agent with the agent's `systemPromptFlag` (Claude Code:
`--append-system-prompt`), before your own arguments. A worker of the profile (see
[Workers](#workers)) gets it too, because it starts through the same command. Thus a
worker's `promptPreamble` holds only what a worker does more. The evaluation fails when
the profile is not `externallySandboxed`, or when its agent has no `systemPromptFlag`.

## Summaries

`agent-summarize <prompt>` (`nix/module/summarize.nix`) gives the text on its input
and the prompt to a coding agent, and prints the answer. A script can use it for a
commit message, for example:

```sh
git diff | agent-summarize "Write a commit message for the diff on stdin."
```

It asks the entries of `programs.agent-sandbox.summarize.order` in that order. Each
entry names an agent, and optionally a profile and a mode:

```nix
programs.agent-sandbox.summarize.order = [
  {
    agent = "claude";
    profile = "work";
  }

  {
    agent = "claude";
    profile = "personal";
    mode = "sandbox+open";
  }
];
```

Without a profile, the entry is the default profile, or the agent itself when it has
no profiles. Without a mode, the agent starts with its main command. That is its
sandbox, or no sandbox on a profile with `externallySandboxed`. With a mode, it starts as
`<agent>-mode <mode>` does. A mode with flags is the name of its variant
(`sandbox+open` is `<agent>-mode --open`, see [Flags](#flags)). When an agent fails, answers nothing or does not answer in
`summarize.timeoutSeconds`, `agent-summarize` asks the next one.

To ask only one agent, give `--agent`, `--profile` or `--mode` (Tab completes their
values). The defaults are the only agent, its default profile and its main command:

```sh
git diff | agent-summarize --profile work --mode sandbox+open "Summarize the diff."
```

Each agent gets the arguments of `agents.<name>.summarizeArgs`: for Claude Code, its
small model and no tools. Only an agent with `summarizeArgs` can summarize.
`agents.<name>.summarizeProtocol` says how the agent gets the prompt and the text. agy
does not read its input in print mode, thus it gets both in one message of its
`stream-json` input. agy has no flag that removes its tools: its `--settings` deny
each kind of tool action. agy saves each answer as a conversation, thus
`agent-summarize` then removes that conversation by its ID (`agy conversations clean
<id>`). The agent starts in an empty directory of its own (`summarize.directory`), thus it reads no
project's instructions. Without a terminal, the sandbox does not ask about the changes
since the last start. It starts the agent, and the next start on a terminal asks.

## Workers

A worker is a second agent that does a task for the agent of your session (the
boss). For example, a boss in `agy-mode --nix` gives a task to Claude Code in an
outside sandbox, examines the changes, runs the builds and the tests in its own
sandbox, and gives the worker the corrections. Name the workers in
`programs.agent-sandbox.workers` (`nix/module/workers.nix`). Each names an agent, a
profile and a mode, as an entry of [Summaries](#summaries) does, and the settings of
its runs:

```nix
programs.agent-sandbox.workers.claude-work = {
  agent = "claude";
  profile = "work";

  # The worker cannot ask you: it denies what it must ask for.
  permissionMode = "acceptEdits";
  allowedTools = [ "mcp__metals__*" ];
  maxTurns = 40;
  timeoutSeconds = 1200;
  promptPreamble = "You cannot run nix. The boss runs the builds and the tests.";
};
```

Start the boss with `--worker <name>`:

```sh
agy-mode --nix --worker claude-work
```

Then the boss has `agent-worker` (`scala/mains/AgentWorker.scala`):

```sh
echo "Add a test for the parser." | agent-worker run
echo "The test fails: <output>. Correct it." | agent-worker run --session <id>
```

`agent-worker run` gives the prompt (on the input, or `--prompt-file <file>` in the
project) to the worker, waits for its end, and shows its answer, its session and the
log of the run. `--session <id>` continues the worker's session, `--model`, `--effort`
and `--max-turns` change one run. A command of the boss can have a time limit, thus a
long run can also go in steps: `agent-worker start`, then `agent-worker wait --seconds
<n>` until it ends. `agent-worker status` shows the state of a run, and `agent-worker
cancel` stops it. `--json` shows the answer as JSON.

Each request of `agent-worker` goes to `agent-worker-host`
(`scala/mains/AgentWorkerHost.scala`) on the socket `worker.sock` of the session, as
the other requests to the outside of the sandbox do. `agent-worker-host` runs outside
the sandbox:

- It starts only the worker of `--worker`, with the command of its entry: the main
  command of the profile, or the command of its mode. A mode of a worker has no
  `--worker`: a worker cannot start a worker.
- The worker starts in the project of the boss, not in a directory that the boss
  gives. It gets the arguments of `agents.<name>.workerArgs` and the settings of its
  entry. The boss gives only the prompt and the options of `agent-worker`.
  `--max-turns` cannot be more than `maxTurns`.
- A session runs one worker at a time, and at most `maxRunsPerSession` runs. A run
  stops after `timeoutSeconds`, and when the session of the boss ends.
- The worker gets none of the environment variables of agent-sandbox.
- Each run keeps its request, its input, the events of the worker, its errors and its
  result in the directory `workers` of the sandbox's state (`stateDir` in
  `nix/module/default.nix`). The boss cannot read them.

`agents.<name>.workerProtocol` says how the worker gets the prompt and how its answer
is read: Claude Code gets the prompt on its input and writes `--output-format
stream-json`. agy gets it in a message of its `stream-json` input.
`agents.<name>.workerFlags` names the flags of the agent for `model`, `effort`,
`maxTurns`, `permissionMode` and `allowedTools`. A worker of an agent without such a
flag cannot have the setting.

The danger of `--worker` is high: the boss runs the worker without a question for each
run, and the worker has its own access, outside the boss's sandbox. A prompt
injection in the boss can thus make the worker do all that the worker can do. Give a
worker only an agent, a profile or a mode whose access you accept for any prompt.
`--worker` does not go with the home mode, `--read-only` or `--offline`: the worker
changes the project, and it sends data to more than the agent's API. Not
`permissionMode = "bypassPermissions"`: then a prompt of the boss could run any
command.

## Changing what the sandbox shows

Change the settings `programs.agent-sandbox.*`:

- `domains`, `tunnels`, `tcp` and `presets` for the network of all agents.
- `readOnly` for the paths of your home that all agents read, `homeHidden` for the
  paths that the home mode hides.
- `agents.<name>.fixedFiles` for the files of an agent's home that the agent cannot
  change (see [Fixed files](#fixed-files)). A definition adds to the files of
  `nix/module/agents.nix`.
- `enabledAgents` for the agents that get their commands (`claude`, `codex`,
  `agy`). It has no default, thus an agent that a later release adds stays off.
- `profiles` for multiple login profiles of an agent (see [Profiles](#profiles)).
- `approvals.dirs.rules` for extra directories outside the project (see
  [Approve a directory](#approve-a-directory)).

A definition of `readOnly` or `homeHidden` adds to the default list
(`nix/module/sandbox-settings.nix`). `lib.mkForce` replaces it. For the paths
and domains of one agent, change `nix/module/agents.nix`. Then switch. Give the agent only what it really needs. Write a path of your home as `~/<path>`
(`nix/module/home-paths.nix`). The settings do not have your home: the
commands put it in place of `~` when they start. Thus the same settings work for each
user. Do not give the agent a path that a program outside the sandbox
runs code from (for example, `~/.local/bin`, `~/.bashrc` or a shared build cache).
Through such a path, the agent could run code outside the sandbox.
