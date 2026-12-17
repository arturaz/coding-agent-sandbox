# The sandbox of the agents (agent-sandbox), and the commands of each agent. On Linux,
# the sandbox is bubblewrap with nono inside it. On macOS, it is nono alone, with
# Seatbelt (`Backend` in agent-sandbox).
# `<agent>` starts the agent in the mode `sandbox`. It reaches only its network domains
# in sandbox-settings.nix. `<agent>-mode <mode>` (agent-mode) starts it in another
# mode of modes.nix, and each flag (`--nix`, `--open`, ...) changes one option of the
# mode (a variant, `modeFlags`). Each mode has one command, with the parts of its
# settings for the values that its flags give (`sandboxedMode`). It gets the
# capabilities of the variant:
# - network `open`: it reaches all of the network, also in the sandbox (network.nix).
# - `system`, `ssh`: it runs the commands of host-commands.nix outside the sandbox
#   (agent-host-command). With `system`, the commands that show the system: on Linux
#   systemctl, journalctl, ps, ... (and `/var/log` read-only), and on macOS launchctl,
#   log, ps, ... With `ssh`, `ssh <host> <command>`.
# - the flags `--ssh-linux <host>` and `--ssh-macos <host>` of a session (not with
#   network `api`): `ssh <host> <command>` with the read-only commands of
#   host-commands.nix, and others after a dialog (`remoteCommands`). With these flags
#   or `--scp <host>`, `scp` copies files to and from the host after a dialog
#   (`remoteCommands.scp`).
# - files `home`: it reads the user's home, but not `homeHidden` (sandbox-settings.nix).
#   It reaches only the agent's own domains that do not send data to other persons,
#   and writes only to its own home.
# - files `project-read-only`: it reads the project, but does not change it.
# - network `api`: it reaches only the agent's own domains that do not send data to
#   other persons, as in the home mode (`apiNetwork`).
# - unsandboxed (with `programs.agent-sandbox.allowUnsandboxed`): no sandbox, from the agent's
#   own install, after the user types CONFIRM (agent-unsandboxed). A profile with
#   `externallySandboxed = true` also runs `agent-unsandboxed` directly as `<agent>-<profile>`
#   (and `<agent>` / `claudeVscodeWrapper` when it is the default profile), without the
#   CONFIRM question. Such a profile has no `-mode` and no `-move-settings` command: the
#   modes of agent-sandbox do not work in the outside sandbox, and the profile does not
#   use the sandbox's home.
# - the flag `--worker <name>` of a session (workers.nix): `agent-worker` gives prompts
#   to a worker agent, which agent-worker-host runs outside the sandbox, in the project.
#   Not in the home mode, a read-only project, or with only the agent's API.
# `<agent>-move-settings` moves the agent's settings from the user's home into the
# sandbox's home. `agent-shell <agent>` starts a shell in the sandbox view of an
# agent, without consuming one-shot grants. Its prompt starts with the name of the
# sandbox.
# In each, `xdg-open` opens only the login pages of the agent in the user's browser
# (agent-open-url). With `programs.agent-sandbox.clipboardImages`, `wl-paste` and
# `xclip` (Linux) or `osascript` (macOS) get the images of the user's clipboard
# (agent-clipboard-images). `agent-denials` shows the requests that nono's proxy refused, from
# nono's audit (`Nono` in agent-sandbox).
{
  config,
  lib,
  pkgs,
  ...
}:
let
  cfg = config.programs.agent-sandbox;
  homePaths = import ./home-paths.nix { inherit lib; };
  access = import ./lib.nix { inherit lib; };
  inherit (pkgs.stdenv.hostPlatform) isDarwin;
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };

  settingsParts = import ../lib/parts.nix { inherit lib; };

  scriptsCommand = import ../lib/scripts-command.nix {
    inherit pkgs lib;
    package = cfg.programPackage;
  };

  state = cfg.stateDir;

  # The only configuration of jj for the review of the watched files (`JJ_CONFIG`), not
  # the user's: no `fix` tools, aliases or signing of the user run on the files that an
  # agent wrote.
  reviewJjConfig = (pkgs.formats.toml { }).generate "agent-sandbox-review-jj.toml" {
    user = {
      name = "agent-sandbox";
      email = "agent-sandbox@localhost";
    };

    # The review must show each watched file. The sandbox compares each of them too.
    snapshot.max-new-file-size = "1GiB";
  };

  # nono's state, with its audit of each session (`Nono` in agent-sandbox).
  nonoState = "${state}/nono";

  # The paths that the home mode do not show. Also nono's audit.
  homeHidden = map (p: "~/${p}") cfg.homeHidden ++ [ state ];

  # The Nix daemon builds outside the sandbox, as root, with all of the network: a
  # fixed-output derivation downloads any URL, and on macOS each build has the
  # network by default. Thus a build can send data out past nono's proxy. Only a mode
  # with `nix` gets the daemon's socket (modes.nix).
  daemonSocket = "/nix/var/nix/daemon-socket";

  # The Nix commands that talk to the Nix daemon. In a mode without `nix`, these
  # wrappers come first in PATH. They point the agent to the flag `--nix`. The real
  # restriction is still hiding `daemonSocket` (Linux) and omitting it from Seatbelt
  # (macOS).
  nixDaemonCommands = [
    "nix"
    "nix-build"
    "nix-channel"
    "nix-collect-garbage"
    "nix-copy-closure"
    "nix-daemon"
    "nix-env"
    "nix-instantiate"
    "nix-prefetch-url"
    "nix-shell"
    "nix-store"
  ];

  # A wrapper for each command in `nixDaemonCommands` when `nixDaemon` is false. It
  # refuses the command and points the agent to the flag `--nix`. The mode `sandbox`
  # always has the variant with `nix` (modes.nix).
  noNixDaemonCommand =
    agentName:
    let
      hint = "Start a session with the Nix daemon instead: ${agentName}-mode --nix.";
    in
    pkgs.writeShellApplication {
      name = "agent-no-nix-daemon";
      runtimeInputs = [ pkgs.coreutils ];

      text = ''
        name=$(basename "$0")
        printf '%s: this sandbox does not connect to the Nix daemon. %s\n' "$name" ${lib.escapeShellArg hint} >&2
        exit 126
      '';
    };

  # The directory of the wrappers in `nixDaemonCommands`, each a link to
  # `noNixDaemonCommand`.
  noNixDaemonBin =
    agentName:
    let
      cmd = noNixDaemonCommand agentName;
    in
    pkgs.runCommand "agent-no-nix-daemon-bin" { } ''
      mkdir -p "$out/bin"
      for name in ${lib.escapeShellArgs nixDaemonCommands}; do
        ln -s ${lib.getExe cmd} "$out/bin/$name"
      done
    '';

  # The names of the sockets in the directory `$AGENT_SANDBOX_SOCKETS` of the sandbox:
  # to it, the agent sends a URL to open (`Opener` in agent-sandbox), a command to
  # run outside the sandbox (`HostCommands`), a request for an image of the
  # clipboard (`Clipboard`), a shared MCP server request (`SharedMcp`), or a request
  # for its worker (`WorkerBroker`).
  sockets = {
    opener = "open-url.sock";
    hostCommand = "host-command.sock";
    clipboard = "clipboard.sock";
    sharedMcp = "shared-mcp.sock";
    dirApproval = "dir_approval.sock";
    remoteCommand = "remote-command.sock";
    scp = "scp.sock";
    worker = "worker.sock";
  };

  # nono waits for agent-approve longer than its dialog waits for the user. Then nono,
  # not the dialog, refuses the request.
  approvalWait = cfg.approvals.timeout + 10;

  # The agent's `xdg-open` (and `BROWSER`). It sends the URL to agent-open-url outside
  # the sandbox. When agent-open-url does not open it, it shows why.
  xdgOpen = pkgs.writeShellApplication {
    name = "xdg-open";
    runtimeInputs = [ pkgs.socat ];

    # `-t`: how long socat waits for the answer after it sent the URL. Opening the URL
    # can take long when xdg-open starts the browser.
    text = ''
      if [ "$#" -ne 1 ]; then
        echo "Usage: xdg-open <url>" >&2
        exit 1
      fi
      answer=$(printf '%s\n' "$1" | socat -t 30 - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/${sockets.opener}")
      if [ -n "$answer" ]; then
        printf '%s\n' "$answer" >&2
        exit 1
      fi
    '';
  };

  # Runs in the sandbox to request read-only or read-write access to an extra
  # directory outside the project (agent-dir-approve).
  requestDirClient = pkgs.writeShellApplication {
    name = "agent-request-dir";

    runtimeInputs = [
      pkgs.socat
      pkgs.coreutils
    ];

    runtimeEnv = {
      DIR_APPROVAL_SOCKET = sockets.dirApproval;
      DIR_APPROVAL_WAIT = toString approvalWait;
    };

    text = builtins.readFile ./inside/request-dir.sh;
  };

  requestDirBin = pkgs.runCommand "agent-request-dir-bin" { } ''
    mkdir -p "$out/bin"
    ln -s ${lib.getExe requestDirClient} "$out/bin/agent-request-dir"
  '';

  # A small Java agent that installs a default Authenticator for nono's proxy
  # (inside/ProxyAuthAgent.java). Compiled to Java 8 bytecode so any JDK loads it.
  javaProxyAuthAgent =
    pkgs.runCommand "java-proxy-auth.jar"
      {
        nativeBuildInputs = [ pkgs.jdk_headless ];
      }
      ''
        cp ${./inside/ProxyAuthAgent.java} ProxyAuthAgent.java
        javac --release 8 -Xlint:-options -d . ProxyAuthAgent.java
        printf 'Manifest-Version: 1.0\nPremain-Class: ProxyAuthAgent\n' > MANIFEST.MF
        jar cfm "$out" MANIFEST.MF ProxyAuthAgent*.class
      '';

  # Runs in the sandbox before the agent. It gives the Java programs the agent's home
  # and nono's proxy (`Config.javaNetwork` in agent-sandbox).
  javaNetwork = pkgs.writeShellApplication {
    name = "java-network";

    runtimeInputs = [
      pkgs.coreutils
      pkgs.findutils
      pkgs.jq
      pkgs.openssl
    ];

    runtimeEnv = {
      JAVA_PROXY_AUTH_AGENT = "${javaProxyAuthAgent}";
    };

    text = builtins.readFile ./inside/java-network.sh;
  };

  # The directory with the agent's `xdg-open`. On macOS also `open`, because there the
  # agents open a URL with `open`, not with BROWSER.
  opener = pkgs.runCommand "agent-opener" { } ''
    mkdir -p "$out/bin"
    ln -s ${lib.getExe xdgOpen} "$out/bin/xdg-open"
    ${lib.optionalString isDarwin ''ln -s ${lib.getExe xdgOpen} "$out/bin/open"''}
  '';

  # How long the agent's clipboard command waits for the image (`clipboardImages`). It
  # is the time that Claude Code waits for it.
  clipboardWait = 30;

  # A clipboard command in the sandbox that reads an image from clipboardReceiver
  # outside the sandbox (clipboard-request.sh).
  clipboardCommand =
    name: script:
    pkgs.writeShellApplication {
      inherit name;

      runtimeInputs = [
        pkgs.socat
        pkgs.coreutils
      ];

      runtimeEnv = {
        CLIPBOARD_SOCKET = sockets.clipboard;
        CLIPBOARD_WAIT = toString clipboardWait;
      };

      text = builtins.readFile ./inside/clipboard-request.sh + builtins.readFile script;
    };

  # The directory with the agent's clipboard commands (`clipboardImages`): on Linux
  # `wl-paste` (wl-paste.sh) and `xclip` (xclip.sh), on macOS `osascript`
  # (osascript.sh). They get only images, from clipboardReceiver outside the sandbox.
  clipboardClient =
    if isDarwin then
      clipboardCommand "osascript" ./inside/osascript.sh
    else
      pkgs.runCommand "agent-clipboard" { } ''
        mkdir -p "$out/bin"
        ln -s ${lib.getExe (clipboardCommand "wl-paste" ./inside/wl-paste.sh)} "$out/bin/wl-paste"
        ln -s ${lib.getExe (clipboardCommand "xclip" ./inside/xclip.sh)} "$out/bin/xclip"
      '';

  # Outside the sandbox, gives the agent's clipboardClient only the images of the
  # user's clipboard: on Linux from wl-paste (clipboard-images-linux.sh), on macOS
  # from pngpaste (clipboard-images-macos.sh).
  clipboardReceiver = pkgs.writeShellApplication {
    name = "agent-clipboard-images";

    runtimeInputs =
      if isDarwin then
        [ pkgs.pngpaste ]
      else
        [
          pkgs.wl-clipboard
          pkgs.gnugrep
        ];

    text = builtins.readFile (
      if isDarwin then ./outside/clipboard-images-macos.sh else ./outside/clipboard-images-linux.sh
    );
  };

  # How long a command outside the sandbox can run (agent-host-command).
  hostCommandTimeout = 30;

  # The settings of each agent-host-command, without its commands.
  hostCommandSettings = {
    timeout = hostCommandTimeout;

    # Enough for the journal of a unit. The agent reads all of it.
    outputLimit = 4 * 1024 * 1024;
    shell = lib.getExe pkgs.dash;
    remote = null;
    scp = null;
  };

  # The socats wait longer than agent-host-command for its answer.
  hostCommandWait = hostCommandTimeout + 10;

  # For a command on a remote host (`remoteCommands`), agent-host-command can first
  # show the dialog and then the editor of the pattern (approvals.nix), each at most
  # `approvals.timeout`.
  remoteCommandWait =
    hostCommandWait + (if cfg.approvals.ssh.enable then 2 * cfg.approvals.timeout else 0);

  # A command in the sandbox that runs outside it, with the same name (its `$0`). It
  # sends its name and arguments to agent-host-command on `socket`, and shows the
  # answer: the exit status on the first line, then the output. socat waits `wait`
  # seconds for the answer.
  hostCommandClientOf =
    { socket, wait }:
    pkgs.writeShellApplication {
      name = "agent-host-command-client";
      runtimeInputs = [
        pkgs.socat
        pkgs.coreutils
      ];

      text = ''
        name=$(basename "$0")
        printf '%s\0' "$name" "$@" | socat -t ${toString wait} - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/${socket}" | {
          if ! IFS= read -r status || [[ ! "$status" =~ ^[0-9]+$ ]]; then
            echo "$name: agent-host-command did not answer. ''${status:-}" >&2
            cat >&2
            exit 1
          fi
          cat
          exit "$status"
        }
      '';
    };

  hostCommandClient = hostCommandClientOf {
    socket = sockets.hostCommand;
    wait = hostCommandWait;
  };

  remoteCommandClient = hostCommandClientOf {
    socket = sockets.remoteCommand;
    wait = remoteCommandWait;
  };

  # A directory with a link to `client` for each of `names`.
  clientLinks =
    client: names:
    pkgs.runCommand "agent-host-commands" { } ''
      mkdir -p "$out/bin"
      for name in ${lib.escapeShellArgs names}; do
        ln -s ${lib.getExe client} "$out/bin/$name"
      done
    '';

  # The directory of the commands in `commands` (an attrset by name), each a link to
  # hostCommandClient.
  hostCommandBin = commands: clientLinks hostCommandClient (lib.attrNames commands);

  # The `ssh` of a session with `--ssh-linux` or `--ssh-macos` (`RemoteCommands` in
  # agent-sandbox). It sends a command for a host of these flags
  # (`AGENT_SANDBOX_SSH_HOSTS`, from agent-sandbox) to the socket of
  # `remoteCommands`. It sends a command for another host to the socket of the mode's
  # `ssh` hosts (modes.nix), when the session has it. Each agent-host-command checks
  # the host again: this command only chooses the socket.
  remoteSsh =
    let
      remote = clientLinks remoteCommandClient [ "ssh" ];
      local = clientLinks hostCommandClient [ "ssh" ];
    in
    pkgs.writeShellApplication {
      name = "ssh";

      text = ''
        IFS=' ' read -r -a hosts <<<"''${AGENT_SANDBOX_SSH_HOSTS:-}"
        for host in "''${hosts[@]}"; do
          if [ "''${1:-}" = "$host" ]; then
            exec ${remote}/bin/ssh "$@"
          fi
        done
        if [ -S "$AGENT_SANDBOX_SOCKETS/${sockets.hostCommand}" ]; then
          exec ${local}/bin/ssh "$@"
        fi
        exec ${remote}/bin/ssh "$@"
      '';
    };

  # After scp or the SFTP server closed its side, socat waits this long for the rest of
  # the data from the other side.
  scpAnswerWait = 60;

  # scp's ssh in the sandbox (`scp -S`, agent-scp-ssh): it sends the copy to the socket
  # of scp, then connects scp to it.
  scpSsh = scriptsCommand {
    name = "agent-scp-ssh";
    passArgs = true;

    settings = {
      socket = sockets.scp;
      socat = lib.getExe pkgs.socat;
      answerWait = scpAnswerWait;
    };
  };

  # The `scp` of a session with hosts of scp (agent-scp): OpenSSH's scp with SFTP and
  # with scpSsh as its ssh.
  scpCommand = scriptsCommand {
    name = "scp";
    subcommand = "agent-scp";

    # Only its `bin` goes into the sandbox, thus no shell loads a completion.
    completions = false;

    settings = {
      scp = "${cfg.sshPackage}/bin/scp";
      ssh = lib.getExe scpSsh;
    };
  };

  # How long one request of `agent-worker` waits for the end of a run. Then it asks
  # again. Shorter than the time limit of an agent's command tool, thus `agent-worker
  # wait --seconds` can stay below it.
  workerWait = 60;

  # `agent-worker` in the sandbox of a boss (`--worker`, workers.nix): it sends the
  # requests of the boss to agent-worker-host.
  workerClient = scriptsCommand {
    name = "agent-worker";

    settings = {
      socket = sockets.worker;
      waitStep = workerWait;
    };
  };

  workerEntries = import ./instance-entry.nix { inherit lib cfg; };

  # The command that starts the worker `w` (`programs.agent-sandbox.workers`), as
  # `WorkerLaunch` of agent-worker-host has it. A sandbox of a worker has no worker
  # (`withWorkers`): a worker cannot start a worker, and the settings of a sandbox do
  # not hold themselves.
  workerLaunch =
    w:
    let
      name = workerEntries.instanceOf w;
      inst = cfg.agentInstances.${name};
      mode = if w.mode == null then "sandbox" else workerEntries.baseMode w;

      sandboxedProgram = lib.getExe (
        sandboxedMode {
          inherit name;
          spec = cfg.agents.${inst.agent};
          inherit (inst) sandboxHome projectStore profile;
        } mode { withWorkers = false; }
      );
    in
    if w.mode == null && inst.externallySandboxed then
      {
        "$type" = "Main";
        program = lib.getExe cfg.instanceCommands.${name};
      }
    else if w.mode == null then
      {
        "$type" = "Main";
        program = sandboxedProgram;
      }
    else
      {
        "$type" = "Mode";
        program = sandboxedProgram;
        flags = cfg.modeFlags.modes.${mode}.json;
        variant = w.mode;
      };

  # The settings of the worker `w` named `workerName`, as `WorkerSpec` of
  # agent-worker-host has them.
  workerSpec =
    workerName: w:
    let
      name = workerEntries.instanceOf w;
      spec = cfg.agents.${cfg.agentInstances.${name}.agent};
    in
    {
      name = workerName;
      command = if w.mode == null then name else "${name}-mode ${w.mode}";
      launch = workerLaunch w;
      args = spec.workerArgs;

      # The names of the cases of `WorkerProtocol` (AgentWorkerHost.scala).
      protocol =
        {
          claudeStreamJson = "ClaudeStreamJson";
          agyStreamJson = "AgyStreamJson";
        }
        .${spec.workerProtocol};

      flags = spec.workerFlags;
      resume = formatResume spec.resume;
      inherit (w)
        model
        permissionMode
        allowedTools
        maxTurns
        ;

      # The names of the cases of `Effort` (Worker.scala).
      effort =
        if w.effort == null then
          null
        else
          {
            low = "Low";
            medium = "Medium";
            high = "High";
            max = "Max";
          }
          .${w.effort};

      timeout = w.timeoutSeconds;
      maxRuns = w.maxRunsPerSession;
      preamble = w.promptPreamble;
    };

  # Outside the sandbox: starts and watches the runs of the workers for the boss.
  # socat runs it for each connection on `sockets.worker`.
  workerHost = scriptsCommand {
    name = "agent-worker-host";
    completions = false;

    settings = {
      # Outside the agents' home: the boss cannot read or change the runs.
      stateDir = "${state}/workers";
      waitLimit = workerWait;
      workers = lib.mapAttrsToList workerSpec cfg.workers;
    };
  };

  # Linux: when the sandbox stops (`setpriv --pdeathsig` sends TERM), removes each of
  # its arguments that is an empty directory (`projectFixedDirs`). rmdir removes only
  # an empty directory: a file that the user put there stays.
  removeEmptyDirs = pkgs.writeShellApplication {
    name = "agent-remove-empty-dirs";
    runtimeInputs = [ pkgs.coreutils ];

    text = ''
      sleeper=""
      trap '[ -n "$sleeper" ] && kill "$sleeper" 2>/dev/null; rmdir -- "$@" 2>/dev/null; exit 0' TERM HUP
      while true; do
        sleep 86400 &
        sleeper=$!
        wait "$sleeper" || true
      done
    '';
  };

  # Linux: starts the agent with a seccomp filter, in nono (seccomp.py).
  seccompFilter = pkgs.writers.writePython3Bin "agent-seccomp" {
    libraries = [ pkgs.python3Packages.seccomp ];
  } (builtins.readFile ./inside/seccomp.py);

  formatResume =
    r:
    if r == null then
      null
    else
      {
        inherit (r) flag;
        join = if r.join == "equals" then "Equals" else "Space";
      };

  # The environment that tells the agent its mode (`sandbox`, a mode of modes.nix,
  # `unsandboxed` or `external`) and its profile. The status line of the agents shows
  # them (agents.nix). A null value gives no variable.
  modeEnv =
    { mode, profile }:
    lib.filterAttrs (_: v: v != null) {
      AGENT_SANDBOX_MODE = mode;
      AGENT_SANDBOX_PROFILE = profile;
    };

  # What the sandbox of `sandboxed` gives the agent, from the same arguments. Both
  # `sandboxed` and agent-mode's `--details` (`accessOf`) use it.
  parts =
    {
      openNetwork ? false,
      hostCommands ? { },
      homeMode ? false,
      apiNetwork ? false,
      updateMode ? false,
      nixDaemon ? false,
      systemMode ? false,
      readOnly,
      domains,
      homeDomains,
      fixedFiles ? { },
      ...
    }:
    let
      # The install sandbox: npm's registry, and the agent's own domains that do not
      # send data to other persons (its installer and updates).
      updateDomains = {
        "registry.npmjs.org" = access.readOnly;
      }
      // homeDomains;

      agentDomains =
        if updateMode then
          updateDomains
        else if apiNetwork then
          homeDomains
        else
          domains;
    in
    {
      hostCommands = cfg.withSuspend hostCommands;

      # Only the install sandbox writes them.
      installs = lib.optionals (!updateMode) sandboxSettings.installs;

      # Each with the file that the sandbox copies when it does not exist
      # (`FixedFile` in agent-sandbox).
      fixed = lib.mapAttrsToList (path: text: {
        inherit path;
        initial = pkgs.writeText (lib.strings.sanitizeDerivationName "agent-fixed-${baseNameOf path}") text;
      }) fixedFiles;

      fixedPaths = lib.attrNames fixedFiles;
      readOnly = readOnly ++ cfg.readOnly;
      systemPaths =
        sandboxSettings.systemPaths ++ lib.optionals systemMode sandboxSettings.systemModePaths;
      hidden = lib.optionals homeMode homeHidden ++ lib.optional (!nixDaemon) daemonSocket;
      inherit agentDomains;

      # Not the domains of all agents with `apiNetwork` and in the install sandbox.
      proxyDomains = cfg.proxyDomains {
        domains = agentDomains;
        inherit openNetwork;
        homeMode = apiNetwork || updateMode;
      };

      # Not with `apiNetwork`: a TCP server gets all that the agent sends.
      tcp = lib.optionalAttrs (!apiNetwork && !updateMode) cfg.tcp;
    };

  # What agent-mode's `--details` shows of the sandbox of `sandboxed` with these
  # arguments (`SandboxAccess` in agent-mode).
  accessOf =
    args@{
      homeMode ? false,
      apiNetwork ? false,
      readOnlyProject ? false,
      openNetwork ? false,
      nixDaemon ? false,
      sshHosts ? { },
      sandboxHome ? cfg.home,
      projectStore ? cfg.projectStore,
      forwardPorts,
      loginPages,
      ...
    }:
    let
      p = parts args;
      exceptFixed = lib.optionalString (
        p.fixedPaths != [ ]
      ) ", except ${lib.concatStringsSep ", " p.fixedPaths}";

      # macOS: in these directories, the session reaches only the project's entry
      # (`ownProjectRules` in agent-sandbox).
      pathNameDirs = lib.attrNames (
        lib.filterAttrs (_: moveIn: moveIn == "pathName") (args.projectState or { })
      );
      ownEntryOnly = lib.optionalString (
        isDarwin && pathNameDirs != [ ]
      ) ", and in ${lib.concatStringsSep ", " pathNameDirs} only the project's entry";
      agentName = args.agentName or args.name;
      dirRules = cfg.approvals.dirs.ruleLists.${agentName} or [ ];
      formatDirRule = r: if r.project == null then r.path else "${r.path} (in ${r.project})";
      nixDirRw = map formatDirRule (
        lib.filter (r: r.answer == "Allow" && r.access == "ReadWrite") dirRules
      );
      nixDirRo = map formatDirRule (
        lib.filter (r: r.answer == "Allow" && r.access == "ReadOnly") dirRules
      );
    in
    {
      readWrite =
        (
          if homeMode then
            [ "${sandboxHome} (the agents' home${exceptFixed})" ]
          else
            lib.optional (!readOnlyProject)
              "the project, except ${
                lib.concatStringsSep ", " (sandboxSettings.projectReadOnly ++ sandboxSettings.projectFixedDirs)
              }"
            ++ [
              "${sandboxHome} (the agents' home${
                lib.optionalString (!isDarwin) ", at the path of your home"
              }${exceptFixed}${ownEntryOnly})"
            ]
            ++
              lib.optional (!isDarwin && args.projectState or { } != { })
                "${projectStore}/<the project> (in the agents' home: ${lib.concatStringsSep ", " (lib.attrNames args.projectState)})"
            ++ nixDirRw
        )
        ++ [
          (if isDarwin then "${sandboxSettings.darwinTmp sandboxHome} (its TMPDIR)" else "/tmp (its own)")
        ];

      # In groups, each of which depends on at most one option of the mode: then the
      # parts of a mode can hold them (nix/lib/parts.nix). agent-mode shows them in the
      # order of the names of the groups.
      readOnly = {
        a-system = if isDarwin then [ "the system's directories (nono's base profile)" ] else p.systemPaths;
        b-project = lib.optional (readOnlyProject && !homeMode) "the project";

        # In the home mode, `readOnly` is in the home.
        c-other = if homeMode then [ "~/ (your home)" ] else p.readOnly ++ nixDirRo;
      };

      inherit (p) hidden;

      domains = if p.proxyDomains == null then null else access.requests cfg.tunnels p.proxyDomains;

      tcp = lib.attrNames p.tcp;

      hostCommands = lib.mapAttrsToList (name: rule: {
        inherit name;
        inherit (rule) verbs;
      }) p.hostCommands;

      # In groups, as `readOnly`.
      other = {
        a-nix =
          lib.optional nixDaemon "the Nix daemon (nix build), which builds and downloads outside the sandbox"
          ++
            lib.optional (nixDaemon && cfg.gitReadOnlyRepos != { })
              "git fetches over ssh, outside the sandbox: ${lib.concatStringsSep ", " (lib.attrNames cfg.gitReadOnlyRepos)} (programs.agent-sandbox.gitReadOnlyRepos)";

        b-approval = lib.optional (
          cfg.approvals.enable && !apiNetwork && !openNetwork
        ) "a domain that is not listed, after you allow it in a dialog (programs.agent-sandbox.approvals)";

        c-dirs =
          lib.optional (cfg.approvals.dirs.enable && !homeMode)
            "a directory outside the project on the next start, after you allow it in a dialog (agent-request-dir)";

        d-fixed =
          lib.optional cfg.clipboardImages "the images of your clipboard, at any time (programs.agent-sandbox.clipboardImages)"
          ++ map (page: "your browser, for the login page ${page}") loginPages
          ++ map (port: "the port of the host in ${port}, if it is set") forwardPorts
          ++ lib.mapAttrsToList (
            name: h: "ssh ${name}: any command as ${h.user}@${h.host}:${toString h.port}, with the key ${h.key}"
          ) sshHosts;

        f-remote =
          lib.optional (!apiNetwork)
            "ssh <host> on the hosts of --ssh-linux and --ssh-macos: the read-only commands without a question${lib.optionalString cfg.approvals.ssh.enable ", the others after you allow them in a dialog"} (programs.agent-sandbox.approvals.ssh); scp with the hosts of --scp, --ssh-linux and --ssh-macos${lib.optionalString cfg.approvals.ssh.enable ", each copy after you allow it in a dialog"} (programs.agent-sandbox.approvals.scp)";

        e-shared-mcp =
          lib.optional (!apiNetwork && cfg.sharedMcp != { })
            "shared sandboxed MCP servers: ${lib.concatStringsSep ", " (lib.attrNames cfg.sharedMcp)} (programs.agent-sandbox.sharedMcp)";

        # Only the tunnels of the domains that the session reaches (`render` in lib.nix).
        g-tunnels =
          let
            tunnels = lib.filter (d: p.proxyDomains != null && p.proxyDomains ? ${d}) (lib.unique cfg.tunnels);
          in
          lib.optional (tunnels != [ ])
            "all requests to ${lib.concatStringsSep ", " tunnels}: nono's proxy does not decrypt their HTTPS traffic (programs.agent-sandbox.tunnels)";
      };
    };

  # The settings of the agent's sandbox (`Config` in agent-sandbox), without its name.
  # With `openNetwork`, it reaches all of the network, also
  # in nono (network.nix). With `hostCommands` (an attrset of the rules of
  # host-commands.nix), it runs these commands outside the sandbox. With
  # `programs.agent-sandbox.allowSuspend`, also `systemctl suspend` (Linux) or `pmset
  # sleepnow` (macOS). With `homeMode`, it reads
  # the user's home in place of a project. With `apiNetwork`, it reaches only
  # `homeDomains`: no TCP servers, no shared MCP servers and no dialog for a domain.
  # With `readOnlyProject`, it does not change the project. `parts` reads the other
  # arguments.
  #
  # With `install` (the agent's `install`, not null), the command first installs the
  # agent, or asks whether to update it, in the install sandbox (`updateMode`): no
  # project, no file of the user, and only the domains of the updates. It can write
  # `installs`. `agentName` is the agent's name, also for its other modes.
  sandboxSettingsOf =
    {
      name,
      program,
      openNetwork ? false,
      homeMode ? false,
      apiNetwork ? false,
      readOnlyProject ? false,
      updateMode ? false,
      nixDaemon ? false,
      systemMode ? false,
      sandboxHome ? cfg.home,
      projectStore ? cfg.projectStore,
      forwardPorts,
      loginPages,
      loginCodePages,
      install ? null,
      watched ? null,
      agentName ? name,
      mcpDaemonSocket ? null,
      profile ? null,
      consumeOnce ? true,
      resume ? null,
      withWorkers ? true,
      sessionInstructions ? null,
      modeCommand ? null,
      ...
    }@args:
    let
      p = parts args;
      inherit (p) hostCommands;
      isMcpDaemon = mcpDaemonSocket != null;

      # git fetches the repositories of `gitReadOnlyRepos` over ssh (git-ssh.nix). Only
      # with the Nix daemon: it is for the flake inputs that Nix fetches.
      withGitSsh = nixDaemon && cfg.gitReadOnlyRepos != { } && !updateMode && !isMcpDaemon;

      protectedDirs = lib.unique [
        cfg.stateDir
        cfg.home
        cfg.profilesDir
        cfg.projectStore
        cfg.unsandboxedPrefix
        sandboxHome
      ];

      # The directories of the agents' home of which each project has its own
      # (`ProjectState` in agent-sandbox).
      projectState = lib.mapAttrsToList (path: moveIn: {
        inherit path;
        moveIn = if moveIn == "pathName" then "PathName" else "Nothing";
      }) (args.projectState or { });

      installSandbox = sandboxed (
        args
        // {
          name = "${agentName}-install";
          inherit (install) program;
          openNetwork = false;
          homeMode = false;
          apiNetwork = false;
          readOnlyProject = false;
          updateMode = true;
          nixDaemon = false;
          systemMode = false;
          hostCommands = { };
          sshHosts = { };
          forwardPorts = [ ];
          loginPages = [ ];
          loginCodePages = { };
          install = null;
        }
      );
      # In a mode without `nix`, put `noNixDaemonBin` first in PATH. Then Nix commands
      # point to the flag `--nix`.
      runProgram =
        if nixDaemon || updateMode then
          program
        else
          pkgs.writeShellApplication {
            name = "${name}-run";

            text = ''
              export PATH="${noNixDaemonBin agentName}/bin''${PATH:+:$PATH}"
              exec ${lib.getExe program} "$@"
            '';
          };
    in
    {
      program = lib.getExe runProgram;

      # All agents without profiles share `cfg.home`, and each profile gets its own.
      inherit sandboxHome;
      inherit (p) readOnly fixed installs;
      inherit (sandboxSettings) keepEnv;

      watch =
        if updateMode || watched == null || (watched.json == { } && watched.trees == [ ]) then
          null
        else
          {
            # The state at the last start, outside the agents' home.
            stamp = "${cfg.stateDir}/watched/${agentName}.json";
            json = lib.mapAttrsToList (path: keys: { inherit path keys; }) watched.json;
            inherit (watched) trees ignore;
            summarized = lib.mapAttrsToList (path: about: { inherit path about; }) watched.summarized;
            ignoreJson = lib.mapAttrsToList (path: keys: { inherit path keys; }) watched.ignoreJson;

            review = {
              # The accepted states, outside the agents' home: the agent cannot change
              # them.
              repo = "${cfg.stateDir}/watched/${agentName}";
              jj = lib.getExe pkgs.jujutsu;
              jjConfig = reviewJjConfig;
              coreutils = "${pkgs.coreutils}/bin";
              command = cfg.reviewCommand;
            };
            sha256sum = lib.getExe' pkgs.coreutils "sha256sum";

            # The same paths as the agents' home, in the trusted files of the user's home.
            trustedLinks =
              if cfg.trustedLinks == null then null else "${cfg.trustedLinks}/${homePaths.relative sandboxHome}";
          };

      install =
        if install == null then
          null
        else
          {
            sandbox = lib.getExe installSandbox;
            inherit (install) installed versions;

            # The time of the last look for an update, outside the agents' home.
            stamp = "${cfg.stateDir}/update-checked/${agentName}";
          };

      # The profile, for the status line of the agents (agents.nix). agent-sandbox
      # adds the name of the sandbox and the mode (`AGENT_SANDBOX_NAME`,
      # `AGENT_SANDBOX_MODE`): they depend on the flags.
      setEnv =
        sandboxSettings.setEnv sandboxHome homeMode
        // lib.optionalAttrs withGitSsh cfg.gitSsh.env
        // modeEnv {
          mode = null;
          inherit profile;
        };

      access =
        if updateMode then
          "Update"
        else if homeMode then
          "Home"
        else
          {
            "$type" = "Project";
            write = if readOnlyProject then "ReadOnly" else "ReadWrite";
          };

      javaNetwork = lib.getExe javaNetwork;
      resume = if updateMode || isMcpDaemon then null else formatResume resume;

      # At each start, the agent gets a text with what its sandbox gives it, as
      # `<agent>-mode --details` shows it (`SessionInstructions` in agentsandbox.lib).
      # Only in a mode (`modeCommand`): not in the install sandbox and in a shared MCP
      # server, where no agent works.
      instructions =
        if sessionInstructions == null || modeCommand == null || updateMode || isMcpDaemon then
          null
        else
          {
            way =
              let
                way = sessionInstructions;
              in
              if way ? flag then
                {
                  "$type" = "Flag";
                  inherit (way) flag;
                }
              else if way ? configKey then
                {
                  "$type" = "ConfigKey";
                  inherit (way.configKey) flag key;
                }
              else
                {
                  "$type" = "AddDir";
                  inherit (way.addDir) flag file;
                };

            access = accessOf args;
            inherit modeCommand;
          };

      backend =
        if isDarwin then
          {
            "$type" = "Seatbelt";
            env = lib.getExe' pkgs.coreutils "env";
            tmp = sandboxSettings.darwinTmp sandboxHome;
            socketDirs = sandboxSettings.darwinSocketDirs sandboxHome;
            inherit projectState;
          }
        else
          {
            "$type" = "Bubblewrap";
            inherit (cfg.linux) bwrap;
            setpriv = lib.getExe' pkgs.util-linux "setpriv";
            seccomp = "${seccompFilter}/bin/agent-seccomp";
            system = p.systemPaths;
            inherit (sandboxSettings) projectReadOnly projectFixedDirs;
            inherit projectStore projectState;
            removeEmptyDirs = lib.getExe removeEmptyDirs;
            socketDir = cfg.forwardedPortsDir;
            inherit (p) hidden;
          };

      network = if openNetwork then "Open" else "Listed";

      nono = {
        program = lib.getExe cfg.nonoPackage;
        profile = cfg.nonoProfile (
          {
            inherit sandboxHome;
            domains = p.agentDomains;
            fixed = p.fixedPaths;
            fixedDirs = p.installs;
            inherit
              openNetwork
              apiNetwork
              updateMode
              nixDaemon
              systemMode
              ;
            daemonMode = isMcpDaemon;
          }
          // lib.optionalAttrs homeMode { home.hidden = p.hidden; }
        );
        state = nonoState;
        profiles = "${state}/profiles";

        # Long enough to look back at the refused requests of the last weeks.
        keepDays = 30;
      };

      forwarding = {
        socat = lib.getExe pkgs.socat;
        shell = lib.getExe pkgs.dash;
        portVars = forwardPorts;

        tcp = lib.mapAttrsToList (server: t: {
          inherit server;
          local = t.localPort;
        }) p.tcp;
      };

      opener = {
        receiver = lib.getExe (scriptsCommand {
          name = "${name}-open-url";
          subcommand = "agent-open-url";
          completions = false;
          settings = {
            pages = loginPages;
            browser = if isDarwin then "MacOpen" else "XdgOpen";

            # With the open network, the browser reaches the agent's localhost.
            codePages = lib.optionals (!openNetwork) (
              lib.mapAttrsToList (page: codePage: { inherit page codePage; }) loginCodePages
            );
          };
        });

        bin = "${opener}/bin";
        socket = sockets.opener;
      };

      # Not with `apiNetwork`, which sends data only to the agent's API, nor in the
      # install sandbox or an MCP daemon sandbox. The open network asks nothing.
      approval =
        if !cfg.approvals.enable || apiNetwork || updateMode || openNetwork || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe (scriptsCommand {
              name = "${name}-approve";
              subcommand = "agent-approve";
              completions = false;

              settings = {
                inherit name;
                instance = agentName;
                dialog = lib.getExe cfg.approvals.dialog;
                pathEditor = lib.getExe cfg.approvals.pathEditor;
                inherit (cfg.approvals) timeout;
                rules = cfg.approvals.ruleLists.${agentName} or [ ];
                saved = "${cfg.approvals.saved}/${agentName}";
              };
            });

            socket = "approve.sock";
            timeout = approvalWait;
          };

      dirAccess =
        if homeMode || updateMode || isMcpDaemon then
          null
        else
          {
            rules = cfg.approvals.dirs.ruleLists.${agentName} or [ ];
            saved = "${cfg.approvals.dirs.saved}/${agentName}";
            onceDir = "${cfg.approvals.dirs.once}/${agentName}";
            onceConsumption = if consumeOnce then "Consume" else "Keep";
            homeHidden = map (h: "~/${h}") cfg.homeHidden;
            inherit protectedDirs;
          };

      dirApproval =
        if !cfg.approvals.dirs.enable || homeMode || updateMode || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe (scriptsCommand {
              name = "${name}-dir-approve";
              subcommand = "agent-dir-approve";
              completions = false;

              settings = {
                inherit name;
                instance = agentName;
                dialog = lib.getExe cfg.approvals.dirs.dialog;
                inherit (cfg.approvals) timeout;
                rules = cfg.approvals.dirs.ruleLists.${agentName} or [ ];
                saved = "${cfg.approvals.dirs.saved}/${agentName}";
                onceDir = "${cfg.approvals.dirs.once}/${agentName}";
                homeHidden = map (h: "~/${h}") cfg.homeHidden;
                inherit protectedDirs;
                readOnlyDirs = p.readOnly;
                platform = if isDarwin then "Darwin" else "Linux";
              };
            });

            bin = "${requestDirBin}/bin";
            socket = sockets.dirApproval;
            answerWait = approvalWait;
          };

      hostCommands =
        if hostCommands == { } || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe (scriptsCommand {
              name = "${name}-host-command";
              subcommand = "agent-host-command";
              completions = false;

              settings = hostCommandSettings // {
                commands = hostCommands;
              };
            });

            bin = "${hostCommandBin hostCommands}/bin";
            socket = sockets.hostCommand;
            answerWait = hostCommandWait;
          };

      # `ssh <host> <command>` on the hosts of `--ssh-linux` and `--ssh-macos`, and scp
      # with the hosts of `--scp` and of these flags, which agent-sandbox gets when it
      # starts (`RemoteCommands`). Not with `apiNetwork` (also the home mode): the agent
      # sends data only to its API, and a command or a copy on a host can send data
      # anywhere. Not in the install sandbox or an MCP daemon sandbox.
      remoteCommands =
        let
          # The dialog of ssh, also for scp. None: a command or a copy that no rule
          # allows fails.
          dialog =
            if cfg.approvals.ssh.enable then
              {
                program = lib.getExe cfg.approvals.ssh.dialog;
                pathEditor = lib.getExe cfg.approvals.pathEditor;
                inherit (cfg.approvals) timeout;
              }
            else
              null;
        in
        if apiNetwork || updateMode || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe (scriptsCommand {
              name = "${name}-remote-command";
              subcommand = "agent-host-command";
              completions = false;

              settings = hostCommandSettings // {
                commands = { };

                remote = {
                  ssh = lib.getExe cfg.sshPackage;
                  rules = cfg.remoteSystemCommands;

                  approval = {
                    inherit name;
                    instance = agentName;
                    rules = cfg.approvals.ssh.ruleLists.${agentName} or [ ];
                    saved = "${cfg.approvals.ssh.saved}/${agentName}";
                    inherit dialog;
                  };
                };
              };
            });

            bin = "${remoteSsh}/bin";
            socket = sockets.remoteCommand;
            answerWait = remoteCommandWait;
            ssh = lib.getExe cfg.sshPackage;
            probeTimeout = hostCommandTimeout;

            scp = {
              receiver = lib.getExe (scriptsCommand {
                name = "${name}-scp";
                subcommand = "agent-host-command";
                completions = false;

                settings = hostCommandSettings // {
                  commands = { };

                  scp = {
                    ssh = lib.getExe cfg.sshPackage;

                    approval = {
                      inherit name;
                      instance = agentName;
                      rules = cfg.approvals.scp.ruleLists.${agentName} or [ ];
                      saved = "${cfg.approvals.scp.saved}/${agentName}";
                      inherit dialog;
                    };
                  };
                };
              });

              bin = "${scpCommand}/bin";
              socket = sockets.scp;
              answerWait = scpAnswerWait;
            };
          };

      # Not in the install sandbox or an MCP daemon sandbox: they do not need the clipboard.
      clipboard =
        if !cfg.clipboardImages || updateMode || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe clipboardReceiver;
            bin = "${clipboardClient}/bin";
            socket = sockets.clipboard;
            answerWait = clipboardWait;
          };

      daemonSocket = mcpDaemonSocket;

      gitSsh =
        if withGitSsh then
          {
            receiver = lib.getExe cfg.gitSsh.receiver;
            inherit (cfg.gitSsh) socket answerWait;
          }
        else
          null;

      # `--worker` (workers.nix). Not in the home mode or with only the agent's API: the
      # worker's API gets the prompt. Not in the install sandbox or an MCP daemon sandbox,
      # and not in the sandbox of a worker (`withWorkers`). `startWorker` in agent-sandbox
      # also refuses `--worker` when the project is read-only (keeping `worker` dependent
      # on only one mode flag, `network`, for `parts.split`).
      worker =
        if !withWorkers || cfg.workers == { } || homeMode || apiNetwork || updateMode || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe workerHost;
            bin = "${workerClient}/bin";
            socket = sockets.worker;

            # A cancel waits for the end of the run too, at most `cancelWait` of
            # agent-worker-host, which is shorter.
            answerWait = workerWait + 10;
            workers = lib.attrNames cfg.workers;
          };

      # Shared sandboxed MCP servers (shared-mcp.nix). Not with `apiNetwork`: a server
      # reaches its own domains. Not in the install sandbox, or a daemon sandbox
      # itself.
      sharedMcp =
        if cfg.sharedMcp == { } || apiNetwork || updateMode || isMcpDaemon then
          null
        else
          {
            receiver = lib.getExe sharedMcpHost;
            bin = "${sharedMcpClient}/bin";
            socket = sockets.sharedMcp;
          };
    };

  # The agent in a sandbox without flags (the install sandbox, the sandbox of a shared
  # MCP server), from the arguments of `sandboxSettingsOf`.
  sandboxed =
    args:
    scriptsCommand {
      inherit (args) name;
      subcommand = "agent-sandbox";
      passArgs = true;

      settings = {
        inherit (args) name;
        command = args.name;
        flags = null;

        settings = {
          base = sandboxSettingsOf args;
          parts = [ ];
        };
      };
    };

  # Moves the agent's `settings` from the user's home into the sandbox's home, but not
  # its `readOnly` paths (agent-move-settings).
  moveSettings =
    name: sandboxHome: spec:
    scriptsCommand {
      name = "${name}-move-settings";
      subcommand = "agent-move-settings";

      settings = {
        home = "~";
        inherit sandboxHome;
        paths = spec.settings;
        keep = map homePaths.relative spec.readOnly;
      };
    };

  # The arguments of `sandboxSettingsOf` for the mode `mode` of `<name>`, with the
  # options of `m` (the mode, or the mode with the value of a flag). The name of the
  # command (`<name>`, `<name>-<mode>`) does not depend on `m`. Thus the parts of the
  # settings that the flags do not change are the same in each value, and Nix builds
  # each of them only once.
  modeArgs =
    {
      name,
      spec,
      sandboxHome ? cfg.home,
      projectStore ? cfg.projectStore,
      agentName ? name,
      profile ? null,
    }:
    mode: m:
    spec
    // {
      name = if mode == "sandbox" then name else "${name}-${mode}";
      inherit
        agentName
        sandboxHome
        projectStore
        profile
        ;
      openNetwork = m.network == "open";
      homeMode = m.files == "home";

      # The home mode reaches only the agent's API too (modes.nix).
      apiNetwork = m.network == "api" || m.files == "home";
      readOnlyProject = m.files == "project-read-only";
      nixDaemon = m.nix;
      systemMode = m.system;
      hostCommands = lib.optionalAttrs m.system cfg.systemCommands // cfg.sshCommands m.ssh;
      sshHosts = m.ssh;

      domains = access.merge [
        spec.domains
        m.domains
      ];

      # For the text of the agent (`instructions` in `sandboxSettingsOf`).
      modeCommand = "${name}-mode";
    };

  # The base and the parts (nix/lib/parts.nix) of `settingsOf`, a function of a mode,
  # for the mode `mode`: a part for each value of each option that the mode or a flag
  # that it takes gives (`modeFlags` in modes.nix).
  partsOf =
    settingsOf: mode:
    settingsParts.split {
      base = settingsOf cfg.modes.${mode};

      variants = map (v: {
        inherit (v) option value;
        settings = settingsOf v.mode;
      }) cfg.modeFlags.modes.${mode}.variants;
    };

  # The command of the mode `mode` of `<name>` (`common`: the arguments of `modeArgs`),
  # with `extra` arguments of `sandboxSettingsOf`. Its settings have the parts of the
  # flags that the mode takes. agent-sandbox merges the base with the parts of the flags
  # in `AGENT_SANDBOX_FLAGS` (`SettingsParts` in agentsandbox.lib).
  sandboxedMode =
    common: mode: extra:
    let
      argsOf = m: modeArgs common mode m // extra;
      p = partsOf (m: sandboxSettingsOf (argsOf m)) mode;
      inherit (argsOf cfg.modes.${mode}) name;
    in
    scriptsCommand {
      inherit name;
      subcommand = "agent-sandbox";
      passArgs = true;

      settings = {
        inherit name;
        command = common.name;
        flags = cfg.modeFlags.modes.${mode}.json;
        settings = p;
      };
    };

  # What agent-mode's `--details` needs of the mode `mode` of `<name>`, in parts: its
  # capabilities and its access.
  detailsOf =
    common: mode:
    partsOf (m: {
      capabilities = capabilitiesOf m;
      access = accessOf (modeArgs common mode m);
    }) mode;

  # What agent-mode needs to know of a mode or a variant (`Capabilities` in agent-mode):
  # from it, agent-mode tells the danger of the variant and what it gives.
  capabilitiesOf = m: {
    files = filesOf m;

    network =
      {
        listed = "Listed";
        api = "Api";
        open = "Open";
      }
      .${m.network};

    system = if m.system then "Shown" else "Hidden";
    nix = if m.nix then "Daemon" else "Off";
    domains = lib.attrNames m.domains;

    ssh = lib.mapAttrsToList (name: h: {
      inherit name;
      target = "${h.user}@${h.host}:${toString h.port}";
    }) m.ssh;
  };

  # The files of the mode `m`, by the names of the cases of `ModeFiles`
  # (agentsandbox.lib).
  filesOf =
    m:
    {
      project = "Project";
      project-read-only = "ProjectReadOnly";
      home = "Home";
    }
    .${m.files};

  # The agent without agent-sandbox, from its own install. With `confirmation = "Ask"`,
  # the user types CONFIRM. With `confirmation = "External"`, an outside sandbox already
  # contains it, so it starts directly. Null when `allowUnsandboxed` is false or the
  # agent has no `unsandboxed` program.
  unsandboxedCommand =
    {
      name,
      commandName ? "${name}-unsandboxed",
      spec,
      unsandboxedEnv ? { },
      confirmation ? "Ask",
      profile ? null,
      args ? [ ],
    }:
    assert lib.elem confirmation [
      "Ask"
      "External"
    ];
    if cfg.allowUnsandboxed && spec.unsandboxed or null != null then
      scriptsCommand {
        name = commandName;
        subcommand = "agent-unsandboxed";
        passArgs = true;

        settings = {
          inherit name confirmation args;
          program = lib.getExe spec.unsandboxed;

          env =
            unsandboxedEnv
            // modeEnv {
              mode = if confirmation == "Ask" then "unsandboxed" else "external";
              inherit profile;
            };

          settingsFiles = lib.mapAttrsToList (path: safe: {
            inherit path safe;
          }) spec.safeProjectSettings;

          resume = formatResume (spec.resume or null);
        };
      }
    else
      null;

  # `<name>-mode <mode>`: starts `<name>` in a mode (agent-mode), with the add-ons of
  # its flags. The commands of the variants are not in PATH. Each variant also has its
  # access, for `--details`.
  modeCommand =
    {
      name,
      spec,
      sandboxHome ? cfg.home,
      projectStore ? cfg.projectStore,
      unsandboxedEnv ? { },
      agentName ? name,
      profile ? null,
    }:
    let
      unsandboxed = unsandboxedCommand {
        inherit
          name
          spec
          unsandboxedEnv
          profile
          ;
      };

      common = {
        inherit
          name
          spec
          sandboxHome
          projectStore
          agentName
          profile
          ;
      };
    in
    scriptsCommand {
      name = "${name}-mode";
      subcommand = "agent-mode";

      settings = {
        inherit name;
        flags = cfg.modeFlags.help;
        workers = lib.attrNames cfg.workers;

        modes = lib.mapAttrsToList (mode: m: {
          name = mode;
          inherit (m) use;
          program = lib.getExe (sandboxedMode common mode { });
          flags = cfg.modeFlags.modes.${mode}.json;
          details = detailsOf common mode;
        }) cfg.modes;

        # The mode without the sandbox, or why the agent does not have it.
        unsandboxed =
          if unsandboxed != null then
            {
              "$type" = "On";
              program = lib.getExe unsandboxed;
            }
          else
            {
              "$type" = "Off";

              reason =
                if spec.unsandboxed or null == null then
                  spec.whyNoUnsandboxed
                else
                  "programs.agent-sandbox.allowUnsandboxed is false.";
            };
      };
    };

  # The default instance of `agent`, or null when none is marked default.
  defaultInstanceOf =
    agent:
    lib.findFirst (e: e.value.agent == agent && e.value.isDefault) null (
      lib.attrsToList cfg.agentInstances
    );

  # The main command (`<name>`) of an agent instance: the sandbox, or `agent-unsandboxed`
  # with `confirmation = "External"` when an outside sandbox already contains the profile.
  instanceMainCommand =
    name: inst:
    let
      spec = cfg.agents.${inst.agent};
    in
    if inst.externallySandboxed then
      unsandboxedCommand {
        inherit name spec;
        commandName = name;
        inherit (inst) unsandboxedEnv profile;
        confirmation = "External";

        # The profile's `instructions` (profiles.nix checks that the agent has the flag).
        args = lib.optionals (inst.instructions != "") [
          spec.systemPromptFlag
          inst.instructions
        ];
      }
    else
      sandboxedMode {
        inherit name spec;
        inherit (inst) sandboxHome projectStore profile;
      } "sandbox" { };

  # `<name>-mode` and `<name>-move-settings` of an agent instance. `agentName` is the
  # instance's name. None when an outside sandbox contains the instance: the modes of
  # agent-sandbox do not work in it, and the instance does not use the sandbox's home.
  instanceSandboxCommands =
    {
      name,
      agentName,
      inst,
    }:
    let
      spec = cfg.agents.${inst.agent};
    in
    lib.optionals (!inst.externallySandboxed) [
      (modeCommand {
        inherit name agentName spec;
        inherit (inst)
          sandboxHome
          projectStore
          unsandboxedEnv
          profile
          ;
      })
      (moveSettings name inst.sandboxHome spec)
    ];

  # For each agent instance: `<name>` (the main command), and `instanceSandboxCommands`.
  instanceCommands = lib.concatLists (
    lib.mapAttrsToList (
      name: inst:
      [ (instanceMainCommand name inst) ]
      ++ instanceSandboxCommands {
        inherit name inst;
        agentName = name;
      }
    ) cfg.agentInstances
  );

  # For each active agent with profiles: `<agent>`, `<agent>-mode` and
  # `<agent>-move-settings` alias to its default profile (`instanceSandboxCommands`).
  profileAliasCommands = lib.concatLists (
    lib.mapAttrsToList (
      agent: _:
      let
        defaultEntry = defaultInstanceOf agent;
      in
      lib.optionals (cfg.profiles.${agent} or { } != { } && defaultEntry != null) (
        let
          defaultName = defaultEntry.name;
          inst = defaultEntry.value;
          defaultCommand = instanceMainCommand defaultName inst;
        in
        [
          (pkgs.runCommand agent { meta.mainProgram = agent; } ''
            mkdir -p "$out/bin"
            ln -s ${lib.getExe defaultCommand} "$out/bin/${agent}"
          '')
        ]
        ++ instanceSandboxCommands {
          name = agent;
          agentName = defaultName;
          inherit inst;
        }
      )
    ) cfg.activeAgents
  );

  commands = instanceCommands ++ profileAliasCommands;

  # The bash startup file of the shell. The prompt starts with the name of the sandbox
  # (`AGENT_SANDBOX_NAME`), thus the user sees which sandbox the shell is in.
  shellRc = pkgs.writeText "agent-shell-bashrc" ''
    if [ -f ~/.bashrc ]; then . ~/.bashrc; fi
    PS1='\[\e[1;33m\](''${AGENT_SANDBOX_NAME})\[\e[0m\] '"''${PS1:-\\h:\\W \\u\\$ }"
  '';

  # Shell views for each sandboxed agent instance and default profile alias.
  shellProgram = pkgs.writeShellApplication {
    name = "agent-shell-bash";
    runtimeInputs = [ pkgs.bashInteractive ] ++ cfg.shellPackages;
    text = ''exec bash --rcfile ${shellRc} "$@"'';
  };

  sandboxedInstances = lib.filterAttrs (_: inst: !inst.externallySandboxed) cfg.agentInstances;

  shellViewModes = lib.mapAttrs (
    name: inst:
    let
      spec = cfg.agents.${inst.agent} // {
        program = shellProgram;
        install = null;
        watched = null;
        resume = null;

        # bash does not take the agent's flags.
        sessionInstructions = null;
      };
    in
    lib.mapAttrsToList (mode: m: {
      name = mode;

      program = lib.getExe (
        sandboxedMode {
          name = "agent-shell-${name}";
          agentName = name;
          inherit spec;
          inherit (inst) sandboxHome projectStore profile;
        } mode { consumeOnce = false; }
      );

      files = filesOf m;
      flags = cfg.modeFlags.modes.${mode}.json;
    }) cfg.modes
  ) sandboxedInstances;

  profileShellAliases = lib.concatLists (
    lib.mapAttrsToList (
      agent: _:
      let
        defaultEntry = defaultInstanceOf agent;
      in
      lib.optional
        (
          cfg.profiles.${agent} or { } != { }
          && defaultEntry != null
          && !defaultEntry.value.externallySandboxed
        )
        {
          name = agent;
          modes = shellViewModes.${defaultEntry.name};
        }
    ) cfg.activeAgents
  );

  shellViews =
    lib.mapAttrsToList (name: modes: { inherit name modes; }) shellViewModes ++ profileShellAliases;

  shellCommand =
    if shellViews == [ ] then
      null
    else
      scriptsCommand {
        name = "agent-shell";
        subcommand = "agent-shell";
        settings = {
          views = shellViews;
          flags = cfg.modeFlags.help;
        };
      };

  # Runs an HTTP MCP server inside its peer sandbox and exposes it on
  # `$AGENT_SANDBOX_SOCKETS/daemon.sock` once `127.0.0.1:$AGENT_MCP_PORT` accepts
  # connections. Forwards TERM to the server so it closes its state cleanly.
  sharedMcpEntrypoint =
    name: server:
    pkgs.writeShellApplication {
      name = "agent-mcp-daemon-${name}";
      runtimeInputs = [
        pkgs.socat
        pkgs.coreutils
      ];

      text = ''
        server_pid=""
        socat_pid=""
        trap '
          if [ -n "$socat_pid" ]; then kill "$socat_pid" 2>/dev/null || true; fi
          if [ -n "$server_pid" ]; then
            kill "$server_pid" 2>/dev/null || true
            wait "$server_pid" 2>/dev/null || true
          fi
          exit 0
        ' TERM INT
        ${lib.escapeShellArgs server.command} &
        server_pid=$!
        while kill -0 "$server_pid" 2>/dev/null; do
          if socat -u /dev/null "TCP:127.0.0.1:$AGENT_MCP_PORT" 2>/dev/null; then
            socat -lf /dev/null "UNIX-LISTEN:$AGENT_SANDBOX_SOCKETS/daemon.sock,fork,unlink-early" "TCP:127.0.0.1:$AGENT_MCP_PORT" &
            socat_pid=$!
            break
          fi
          sleep 0.1
        done
        wait "$server_pid"
        status=$?
        if [ -n "$socat_pid" ]; then kill "$socat_pid" 2>/dev/null || true; fi
        exit "$status"
      '';
    };

  # Peer sandbox for one shared MCP server: project read-write, listed network domains
  # (no agent APIs), no host commands or clipboard.
  sharedMcpDaemon =
    name: server:
    sandboxed {
      name = "agent-mcp-${name}";
      program = sharedMcpEntrypoint name server;
      readOnly = server.readOnly;
      domains = server.domains;
      homeDomains = { };
      forwardPorts = [ ];
      loginPages = [ ];
      loginCodePages = { };
      mcpDaemonSocket = "daemon.sock";
    };

  sharedMcpServerSettings = lib.mapAttrs (name: server: {
    daemon = lib.getExe (sharedMcpDaemon name server);
    inherit (server) endpoint readyTimeout;
  }) cfg.sharedMcp;

  # Host-side supervisor for shared MCP servers, run by socat on `sockets.sharedMcp`.
  sharedMcpHost = scriptsCommand {
    name = "agent-mcp-host";
    subcommand = "agent-mcp-host";
    completions = false;

    settings = {
      stateDir = "${state}/shared-mcp";
      socat = lib.getExe pkgs.socat;
      servers = sharedMcpServerSettings;
    };
  };

  # Client command (`agent-mcp <name>`) used in `.mcp.json` / `.codex/config.toml` /
  # `.agents/mcp_config.json`, both inside and outside `agent-sandbox`.
  sharedMcpClient = scriptsCommand {
    name = "agent-mcp";
    subcommand = "agent-mcp";

    settings = {
      stateDir = "${state}/shared-mcp";
      socket = sockets.sharedMcp;
      socat = lib.getExe pkgs.socat;
      servers = sharedMcpServerSettings;
    };
  };

  # Shows the requests that nono's proxy refused, outside the sandbox.
  denials = scriptsCommand {
    name = "agent-denials";
    settings = {
      state = nonoState;

      # The time of the last `agent-denials clear`.
      cleared = "${state}/denials-cleared";
    };
  };

  # The VS Code extension of Claude Code starts this program in place of its own
  # `claude` (`claudeVscodeWrapper`). Its first argument is the path of the
  # extension's own `claude`. The agent in the sandbox replaces it, so it is removed.
  defaultClaudeEntry = defaultInstanceOf "claude";

  claudeVscode =
    let
      name = defaultClaudeEntry.name;
      inst = defaultClaudeEntry.value;
      cmd = instanceMainCommand name inst;
    in
    pkgs.writeShellApplication {
      name = "claude-vscode";
      runtimeInputs = [ cmd ];

      text = ''
        if [[ "''${1:-}" == /*/claude ]]; then shift; fi
        exec ${name} "$@"
      '';
    };
in
{
  options.programs.agent-sandbox = {
    # Linux: the Unix sockets of the ports that the agent reaches on the host's loopback
    # (`forwardPorts`, `Backend.Bubblewrap` of agent-sandbox), and of the session's
    # sockets (`sockets`).
    forwardedPortsDir = lib.mkOption {
      type = lib.types.str;
      internal = true;
      readOnly = true;
      default = "/run/forwarded-ports";
      description = "The directory in the sandbox with the sockets of the forwarded ports.";
    };

    package = lib.mkOption {
      type = lib.types.package;
      readOnly = true;
      description = "All the commands: those of each agent, `agent-shell`, `agent-denials`, `agent-approvals` and `agent-summarize`.";

      default = pkgs.buildEnv {
        name = "agent-sandbox";
        paths =
          commands
          ++ lib.optional (shellCommand != null) shellCommand
          ++ [ denials ]
          ++ lib.optional (cfg.sharedMcp != { }) sharedMcpClient
          ++ lib.optional (cfg.approvals.command != null) cfg.approvals.command
          ++ lib.optional (cfg.summarize.command != null) cfg.summarize.command;
      };
    };

    claudeVscodeWrapper = lib.mkOption {
      type = lib.types.nullOr lib.types.path;
      readOnly = true;

      description = ''
        The program that the VS Code extension of Claude Code starts in place of its own
        `claude` (its setting `claudeCode.claudeProcessWrapper`): Claude Code in the
        sandbox. Null when Claude Code is not in `enabledAgents`.
      '';

      default =
        if cfg.activeAgents ? claude && defaultClaudeEntry != null then lib.getExe claudeVscode else null;
    };

    clipboardImages = lib.mkOption {
      type = lib.types.bool;
      default = false;

      description = ''
        Whether the agent can read the images of your clipboard, for example to paste
        a screenshot into Claude Code or agy. On Linux (Wayland), the agent's
        `wl-paste` and `xclip` get only images (PNG, JPEG, WebP, GIF, BMP). On macOS,
        the agent's `osascript` runs only the scripts with which Claude Code reads a
        PNG image. The agent never gets the text of the clipboard. It can read the
        image in the clipboard at any time, not only when you paste it. Thus do not
        copy an image with secrets when an agent runs.
      '';
    };

    readOnly = lib.mkOption {
      type = lib.types.listOf homePaths.type;

      description = ''
        The paths of the user's home (`~/<path>`) that all agents read. Each agent adds
        its own (`agents.<name>.readOnly`). Definitions add to the default list
        (`readOnly` in sandbox-settings.nix). `lib.mkForce` replaces it. Do not give a
        path that a program outside the sandbox runs code from (`~/.bashrc`,
        `~/.local/bin`). Through it, the agent could run code outside the sandbox.
      '';
    };

    homeHidden = lib.mkOption {
      type = lib.types.listOf (lib.types.strMatching "[^/~].*");

      description = ''
        The paths relative to the user's home that the home mode does not show:
        credentials, keys, browser profiles, histories. Definitions add to the default
        list (`homeHidden` in sandbox-settings.nix). `lib.mkForce` replaces it.
      '';
    };

    instanceCommands = lib.mkOption {
      type = lib.types.attrsOf lib.types.package;
      internal = true;
      readOnly = true;
      description = "The main command (`<name>`) of each agent instance, by the instance's name.";
      # Without the nulls: a profile with `externallySandboxed` has no command when
      # `allowUnsandboxed` is false, and an assertion of profiles.nix says so.
      default = lib.filterAttrs (_: c: c != null) (lib.mapAttrs instanceMainCommand cfg.agentInstances);
    };

    instanceModeCommands = lib.mkOption {
      type = lib.types.attrsOf (lib.types.attrsOf lib.types.package);
      internal = true;
      readOnly = true;

      description = ''
        The command of each mode of each agent instance, by the instance's name and the
        mode's name: what `<name>-mode <mode>` starts. With flags, it gets them in
        `AGENT_SANDBOX_FLAGS`. None for an instance that an outside sandbox contains.
      '';

      default = lib.mapAttrs (
        name: inst:
        lib.optionalAttrs (!inst.externallySandboxed) (
          lib.mapAttrs (
            mode: _:
            sandboxedMode {
              inherit name;
              spec = cfg.agents.${inst.agent};
              inherit (inst) sandboxHome projectStore profile;
            } mode { }
          ) cfg.modes
        )
      ) cfg.agentInstances;
    };

    partsMismatches = lib.mkOption {
      type = lib.types.listOf lib.types.str;
      internal = true;
      readOnly = true;

      description = ''
        For the test of the parts of the settings (tests/default.nix): each flag and
        each pair of flags of each mode of each agent instance, as `<instance>:
        <variant>`, whose merged parts (nix/lib/parts.nix) are not the settings of the
        mode with these flags. Then an option changes the settings in a way that
        depends on another option.
      '';

      default = lib.concatLists (
        lib.mapAttrsToList (
          name: inst:
          let
            common = {
              inherit name;
              spec = cfg.agents.${inst.agent};
              inherit (inst) sandboxHome projectStore profile;
            };
          in
          lib.optionals (!inst.externallySandboxed) (
            lib.concatLists (
              lib.mapAttrsToList (
                mode: _:
                let
                  settingsOf = m: {
                    sandbox = sandboxSettingsOf (modeArgs common mode m);
                    details = {
                      capabilities = capabilitiesOf m;
                      access = accessOf (modeArgs common mode m);
                    };
                  };

                  p = partsOf settingsOf mode;

                  partOf =
                    m: option:
                    (lib.findFirst (
                      x: x.option == option && x.value == cfg.modeFlags.valueKey m.${option}
                    ) (throw "No part for ${option} in ${mode}.") p.parts).settings;

                  merged = m: lib.foldl' settingsParts.merge p.base (map (partOf m) cfg.modeFlags.options);
                in
                lib.concatMap (
                  c:
                  lib.optional (merged c.mode != settingsOf c.mode)
                    "${name}: ${lib.concatStringsSep "+" ([ mode ] ++ c.set)}"
                ) cfg.modeFlags.modes.${mode}.checked
              ) cfg.modes
            )
          )
        ) cfg.agentInstances
      );
    };

    activeAgents = lib.mkOption {
      internal = true;
      readOnly = true;
      description = "The agents of `enabledAgents`, by name.";
      default = lib.getAttrs (lib.unique cfg.enabledAgents) cfg.agents;
    };
  };

  config.programs.agent-sandbox = {
    inherit (sandboxSettings) readOnly homeHidden;

    # The home mode write to the agent's home. A hidden path over it would hide the
    # agent's own files.
    assertions = map (path: {
      assertion = !(lib.hasPrefix "${path}/" "${cfg.home}/");
      message = "programs.agent-sandbox.homeHidden: ${path} hides the agents' home ${cfg.home}.";
    }) homeHidden;
  };
}
