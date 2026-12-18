# coding-agent-sandbox

Claude Code (`claude`), Codex (`codex`) and the Antigravity CLI (`agy`), each in a
sandbox, on Linux and macOS, as a Nix flake.

An agent in the sandbox reads and changes only your project. It does not see the other
files of your home (ssh keys, the logins of `gh` and the clouds, browser profiles),
and it cannot push as you. It reaches only a list of network domains, and on each
domain only the requests that it needs: for example, GitHub only to read and fetch,
npm only to read. Thus a prompt injection (in a web page, an issue or a dependency)
that tells the agent to send your files somewhere finds nothing to send and no way
out.

- **Linux:** [bubblewrap](https://github.com/containers/bubblewrap) shows the agent
  only the project, the system and a home of its own.
  [nono](https://github.com/nolabs-ai/nono) inside it lets the agent reach only the
  listed domains.
- **macOS:** nono with Seatbelt, the sandbox of macOS, does both.
- **Windows:** not tested. In WSL2, the Linux sandbox can work, because WSL2 has a
  Linux kernel. Before you use it, do these checks:
  - Make sure that `/sys/kernel/security/lsm` has `landlock`. nono needs Landlock.
  - Make sure that the agent cannot start a Windows program (an `.exe`). A Windows
    program runs outside the sandbox.
  - Keep the project in the file system of WSL, not in `/mnt/c`.

## The commands

For each agent (here `claude`):

- `claude`: the agent in the sandbox. Use it for most work.
- `claude-mode [<mode>] [<flags>]`: the agent in another mode. Without a mode, it
  is the sandbox. `claude-mode --help` shows the danger of each mode, when to
  use it, and the flags that it takes. `claude-mode --details` shows exactly what each
  mode can read, write and reach.
  - `home`: your home read-only, without the credentials, and only the agent's API.
  - `unsandboxed`: no sandbox, only after you type `CONFIRM`.
  - Your own modes (`programs.agent-sandbox.modes`), for example one with more
    domains, or with ssh to some hosts.

  A flag changes one capability of any mode, when the rules of the mode allow it:
  - `--nix`: the Nix daemon (`nix build`). The daemon builds outside the sandbox, with
    all of the network, thus its danger is high. `claude` alone has no Nix daemon.
    The home mode and `--offline` do not take it.
  - `--open`: all of the network (for the login).
  - `--offline`: only the agent's API. Not GitHub, npm or the Nix cache.
  - `--read-only`: the project, read-only.
  - `--system`: commands that only show the system (`systemctl status`, `journalctl`,
    `ps`, ...).
  - Your own flags (`programs.agent-sandbox.flags`), for example one that takes a
    mode with the open network back to the listed domains.

  For example, `claude-mode --nix --system` is the sandbox with the Nix daemon and
  the system. `claude-mode --read-only --offline` is for a review of code that you do
  not trust: the agent changes nothing, and sends data only to its vendor.
- `claude-move-settings`: moves your settings and login into the sandbox's home.

With `programs.agent-sandbox.profiles`, one agent can have multiple isolated logins
(for example, `claude-personal` and `claude-work`). Each profile gets its own sandbox
home, commands and unsandboxed config directory. Set `default = true` on one profile
so that `claude` uses it. Set `externallySandboxed = true` on a profile when an
outside sandbox already contains it and it must start without agent-sandbox. Such a
profile has no `-mode` command.

Also `agent-shell <agent>` (a shell in that agent's sandbox view, without consuming
one-shot grants),
`agent-denials` (the requests that the proxy refused, to find a missing domain) and
`agent-summarize` (it asks the agents in a set order about the text on its input, see
docs/agent-sandbox.md).

When an agent sends a request to a domain that is not listed, a dialog shows its
method and URL (for HTTPS) and asks you: deny it once, deny or allow it for the
session, or always deny or allow it. The answers "always" are rules of the agent and
profile, which you can move into the Nix settings (`agent-approvals`,
`programs.agent-sandbox.approvals.rules`).

When an agent needs a directory outside the project, it runs
`agent-request-dir <ro|rw> <dir>`. A dialog asks you to deny or allow it (once on
the next start, for this project, or for all projects). Restart the session to
mount the approved directory, or pass `--ro <dir>` / `--rw <dir>` to
`<agent>-mode`. `agent-approvals` also prints saved permanent directory rules as Nix
(`programs.agent-sandbox.approvals.dirs.rules`).

With `--ssh-linux <host>` or `--ssh-macos <host>` (to `<agent>-mode` or
`agent-shell`), the agent runs `ssh <host> <command>` on that host, with your own ssh
settings and keys, and with no change on the host. The read-only commands of the host's
system (`systemctl status`, `df`, `ps`, ...) run without a question. A dialog asks you
about the other commands. `agent-approvals` also prints these saved rules as Nix
(`programs.agent-sandbox.approvals.ssh.rules`). With `--scp <host>`, and also with
`--ssh-linux` and `--ssh-macos`, the agent copies files with `scp` to and from that
host. A dialog asks you about each copy, unless a rule
(`programs.agent-sandbox.approvals.scp.rules`) decides it.

With `--worker <name>` (to `<agent>-mode`), the agent (the boss) gives tasks to a
worker agent of `programs.agent-sandbox.workers` with `agent-worker`. The worker works
in the project outside the boss's sandbox, with its own access. The boss examines the
changes, runs the checks, and continues the worker's session until the work is done.
See docs/agent-sandbox.md.

With `programs.agent-sandbox.clipboardImages = true`, you can paste images (for
example, screenshots) into Claude Code, on Linux with Wayland and on macOS. The agent
gets only the images of the clipboard, never its text. It is off by default: the agent
can read the image at any time.

[docs/agent-sandbox.md](docs/agent-sandbox.md) tells what the sandbox shows, how the
network works, and what an agent can still do.

## Install

You need [Nix](https://nixos.org/download) with flakes (Nix, Lix or Determinate Nix).
First add the binary cache (see [The binary cache](#the-binary-cache)), else your
machine builds nono and the program itself.

### With Home Manager (also with nix-darwin or NixOS)

Add the flake to your inputs:

```nix
inputs.coding-agent-sandbox.url = "github:arturaz/coding-agent-sandbox";
```

Import its module into your home, and turn it on:

```nix
{
  imports = [ inputs.coding-agent-sandbox.homeManagerModules.default ];
  programs.agent-sandbox = {
    enable = true;

    # The agents to turn on: any of "claude", "codex" and "agy".
    enabledAgents = [ "claude" ];
  };
}
```

`enabledAgents` has no default: an agent that a later release adds stays off until you
add it. To turn on all agents, also those of later releases, import
`inputs.coding-agent-sandbox.lib.allAgents`.

On NixOS, also import `inputs.coding-agent-sandbox.nixosModules.default` into the
system's configuration: the agents' programs need nix-ld.

### Without Home Manager

With the default settings and all agents:

```sh
nix profile install github:arturaz/coding-agent-sandbox
```

To change the settings, make a flake of your own with
`coding-agent-sandbox.lib.mkAgentSandbox { pkgs; modules = [ ... ]; }`, and install its
package.

### Without flakes

`default.nix` gives the same outputs:

```nix
(import (fetchTarball "https://github.com/arturaz/coding-agent-sandbox/archive/main.tar.gz")).homeManagerModules.default
```

### Linux

On Ubuntu 23.10 and later, AppArmor needs Ubuntu's own bubblewrap. See
[docs/linux.md](docs/linux.md).

### macOS

Before you trust the sandbox on a Mac, do the checks in
[docs/verify-macos.md](docs/verify-macos.md).

## The first start

Run `claude` (or `codex`, `agy`) in a project. The first time, the sandbox installs it
into the sandbox's home. At the first start of each day, it asks whether to update the
agent when a new version is available (docs/agent-sandbox.md, "Installs and updates"). To keep your settings and login, stop all sessions of the agent and
run `claude-move-settings` first. Else log in with `claude-mode --open`.

Before each start, the sandbox shows what changed in the files that all sessions use
(MCP servers, skills), and asks. Type `d` to see the changes in jjui, or in the command
of `programs.agent-sandbox.reviewCommand` (docs/agent-sandbox.md, "Review the
changes"). A new Home Manager generation of these files causes no question
(`programs.agent-sandbox.trustedLinks`).

## Settings for a team

All settings are `programs.agent-sandbox.*`. A team puts its settings into one module,
and each person imports it:

```nix
{ coding-agent-sandbox, ... }:
{
  programs.agent-sandbox = {
    # Sets of domains: github, npm, nixCache and maven are on by default.
    presets.nixCache = false;

    # More domains, each with only the requests that the agents need.
    domains."gitlab.example.com" = coding-agent-sandbox.lib.access.readOnly;

    # A TCP server (a database): the agent connects to 127.0.0.1:5432.
    tcp."db.example.com:5432" = { };

    # A private flake input (`git+ssh://`): with `--nix`, git in the sandbox fetches it
    # through ssh outside the sandbox. It cannot push.
    gitReadOnlyRepos."github.com/team/private-input.git" = { };

    # A shared sandboxed HTTP MCP server: agents connect with `agent-mcp metals`.
    sharedMcp.metals.command = [
      "sh"
      "-c"
      ''exec metals-mcp --workspace "$AGENT_MCP_WORKSPACE" --port "$AGENT_MCP_PORT"''
    ];

    # Paths of the home that all agents read, and paths that the home mode hides.
    readOnly = [ "~/.config/team-tool" ];
    homeHidden = [ ".config/team-secrets" ];

    # Only Claude Code. A person can add more agents in their own settings: the
    # definitions merge.
    enabledAgents = [ "claude" ];

    # A mode of the team: `claude-mode deploy`. The agent runs `ssh web <command>`,
    # with a key of this mode only.
    modes.deploy = {
      use = "a deploy of the service.";
      domains."registry.example.com" = coding-agent-sandbox.lib.access.readOnly;
      ssh.web = {
        host = "web.example.com";
        user = "agent";
        key = "~/.ssh/agent-sandbox/deploy-web";
      };
    };
  };
}
```

A definition of `readOnly` or `homeHidden` adds to the default list. Each domain and
each TCP server is a way for an agent to send data out, so add one only for a reason.
The same applies to a mode: `claude-mode --help` shows its danger. See
[docs/agent-sandbox.md](docs/agent-sandbox.md#your-own-modes).
See [docs/agent-sandbox.md](docs/agent-sandbox.md#changing-what-the-sandbox-shows).

## The binary cache

The flake's packages (nono with a patch, and the Scala Native program) are in a binary
cache on GitHub Pages, signed with the key of the maintainer. Add it to the settings of
Nix, as root:

```
extra-substituters = https://arturaz.github.io/coding-agent-sandbox
extra-trusted-public-keys = coding-agent-sandbox-1:DKgZ5aKIWiwLEIlaVpGA//1qef7aohgYBQPGuQvbqtw=
```

- Nix and Lix: `/etc/nix/nix.conf`, then restart the Nix daemon.
- Determinate Nix: `/etc/nix/nix.custom.conf`.
- NixOS and nix-darwin: `nix.settings.extra-substituters` and
  `nix.settings.extra-trusted-public-keys`.

The cache has the builds of the flake's own nixpkgs only. Thus do not set
`inputs.coding-agent-sandbox.inputs.nixpkgs.follows`.

## Development

- `nix flake check`: builds the packages, a Home Manager home and a team's settings,
  checks that wrong settings fail, and on Linux runs a VM with the sandbox
  (`tests/`). CI (`.github/workflows/ci.yml`) evaluates the flake with each kind of
  Nix and builds the binary cache. It does not build or run the checks. Run `nix flake
  check` before a push.
- The program: `scala/` and `project.scala` (Scala Native, with scala-cli). After a
  change to the dependencies, update `depsHash` in `packages/agent-sandbox.nix`.
- [AGENTS.md](AGENTS.md) has the rules for the code.

## License

Copyright 2026 Artūras Šlajus.

The [Blue Oak Model License 1.0.0](LICENSE.md), except
`packages/nono/fallback-route.patch`, a patch of nono's source code, which is under
nono's license, the Apache License 2.0.
