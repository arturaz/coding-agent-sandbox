# The sandbox of the agents (agent-sandbox), and the commands of each agent. On Linux,
# the sandbox is bubblewrap with nono inside it. On macOS, it is nono alone, with
# Seatbelt (`Backend` in agent-sandbox).
# `<agent>` starts the agent in the mode `sandbox`. It reaches only its network domains
# in sandbox-settings.nix. `<agent>-mode <mode>` (agent-mode) starts it in another
# mode of modes.nix (`sandboxModes`), with the capabilities of that mode:
# - network `open`: it reaches all of the network, also in the sandbox (network.nix).
# - `system`, `ssh`: it runs the commands of host-commands.nix outside the sandbox
#   (agent-host-command). With `system`, the commands that show the system: on Linux
#   systemctl, journalctl, ps, ... (and `/var/log` read-only), and on macOS launchctl,
#   log, ps, ... With `ssh`, `ssh <host> <command>`.
# - files `home`: it reads the user's home, but not `homeHidden` (sandbox-settings.nix).
#   It reaches only the agent's own domains that do not send data to other persons,
#   and writes only to its own home.
# - unsandboxed (with `programs.agent-sandbox.allowUnsandboxed`): no sandbox, from the agent's
#   own install, after the user types CONFIRM (agent-unsandboxed). A profile with
#   `externallySandboxed = true` also runs `agent-unsandboxed` directly as `<agent>-<profile>`
#   (and `<agent>` / `claudeVscodeWrapper` when it is the default profile), without the
#   CONFIRM question. Such a profile has no `-mode` and no `-move-settings` command: the
#   modes of agent-sandbox do not work in the outside sandbox, and the profile does not
#   use the sandbox's home.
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
  # wrappers come first in PATH. They point the agent to the nix mode. The real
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
  # refuses the command and points the agent to a mode with `nix`.
  noNixDaemonCommand =
    agentName:
    let
      nixModes = lib.attrNames (lib.filterAttrs (_: m: m.nix) cfg.modes);

      hint =
        if cfg.modes ? nix && cfg.modes.nix.nix then
          "Start a session in the nix mode instead: ${agentName}-mode nix."
        else if nixModes != [ ] then
          "Start a session in a mode with nix instead: ${
            lib.concatMapStringsSep ", " (m: "${agentName}-mode ${m}") nixModes
          }."
        else
          "Add a mode with nix = true in programs.agent-sandbox.modes.";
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
  # clipboard (`Clipboard`), or a shared MCP server request (`SharedMcp`).
  sockets = {
    opener = "open-url.sock";
    hostCommand = "host-command.sock";
    clipboard = "clipboard.sock";
    sharedMcp = "shared-mcp.sock";
    dirApproval = "dir_approval.sock";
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

  # The socats wait longer than agent-host-command for its answer.
  hostCommandWait = hostCommandTimeout + 10;

  # A command in the sandbox that runs outside it, with the same name (its `$0`). It
  # sends its name and arguments to agent-host-command, and shows the answer: the
  # exit status on the first line, then the output.
  hostCommandClient = pkgs.writeShellApplication {
    name = "agent-host-command-client";
    runtimeInputs = [
      pkgs.socat
      pkgs.coreutils
    ];

    text = ''
      name=$(basename "$0")
      printf '%s\0' "$name" "$@" | socat -t ${toString hostCommandWait} - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/${sockets.hostCommand}" | {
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

  # The directory of the commands in `commands` (an attrset by name), each a link to
  # hostCommandClient.
  hostCommandBin =
    commands:
    pkgs.runCommand "agent-host-commands" { } ''
      mkdir -p "$out/bin"
      for name in ${lib.escapeShellArgs (lib.attrNames commands)}; do
        ln -s ${lib.getExe hostCommandClient} "$out/bin/$name"
      done
    '';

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
        else if homeMode then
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

      # Not the domains of all agents in the home mode and the install sandbox.
      proxyDomains = cfg.proxyDomains {
        domains = agentDomains;
        inherit openNetwork;
        homeMode = homeMode || updateMode;
      };

      # Not in the home mode: a TCP server gets all that the agent sends.
      tcp = lib.optionalAttrs (!homeMode && !updateMode) cfg.tcp;
    };

  # What agent-mode's `--details` shows of the sandbox of `sandboxed` with these
  # arguments (`SandboxAccess` in agent-mode).
  accessOf =
    args@{
      homeMode ? false,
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
            [
              "the project, except ${
                lib.concatStringsSep ", " (sandboxSettings.projectReadOnly ++ sandboxSettings.projectFixedDirs)
              }"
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

      readOnly =
        (if isDarwin then [ "the system's directories (nono's base profile)" ] else p.systemPaths)
        # In the home mode, `readOnly` is in the home.
        ++ (if homeMode then [ "~/ (your home)" ] else p.readOnly ++ nixDirRo);

      inherit (p) hidden;

      domains =
        if p.proxyDomains == null then
          null
        else
          lib.mapAttrsToList (domain: endpoints: { inherit domain endpoints; }) p.proxyDomains;

      tcp = lib.attrNames p.tcp;

      hostCommands = lib.mapAttrsToList (name: rule: {
        inherit name;
        inherit (rule) verbs;
      }) p.hostCommands;

      other =
        lib.optional nixDaemon "the Nix daemon (nix build), which builds and downloads outside the sandbox"
        ++ lib.optional (
          cfg.approvals.enable && !homeMode && !openNetwork
        ) "a domain that is not listed, after you allow it in a dialog (programs.agent-sandbox.approvals)"
        ++
          lib.optional (cfg.approvals.dirs.enable && !homeMode)
            "a directory outside the project on the next start, after you allow it in a dialog (agent-request-dir)"
        ++ lib.optional cfg.clipboardImages "the images of your clipboard, at any time (programs.agent-sandbox.clipboardImages)"
        ++ map (page: "your browser, for the login page ${page}") loginPages
        ++ map (port: "the port of the host in ${port}, if it is set") forwardPorts
        ++ lib.mapAttrsToList (
          name: h: "ssh ${name}: any command as ${h.user}@${h.host}:${toString h.port}, with the key ${h.key}"
        ) sshHosts
        ++
          lib.optional (!homeMode && cfg.sharedMcp != { })
            "shared sandboxed MCP servers: ${lib.concatStringsSep ", " (lib.attrNames cfg.sharedMcp)} (programs.agent-sandbox.sharedMcp)";
    };

  # The agent in the sandbox. With `openNetwork`, it reaches all of the network, also
  # in nono (network.nix). With `hostCommands` (an attrset of the rules of
  # host-commands.nix), it runs these commands outside the sandbox. With
  # `programs.agent-sandbox.allowSuspend`, also `systemctl suspend` (Linux) or `pmset
  # sleepnow` (macOS). With `homeMode`, it reads
  # the user's home in place of a project, and reaches only `homeDomains`. `parts`
  # reads the other arguments.
  #
  # With `install` (the agent's `install`, not null), the command first installs the
  # agent, or asks whether to update it, in the install sandbox (`updateMode`): no
  # project, no file of the user, and only the domains of the updates. It can write
  # `installs`. `agentName` is the agent's name, also for its other modes.
  sandboxed =
    {
      name,
      program,
      openNetwork ? false,
      homeMode ? false,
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
      mode ? null,
      profile ? null,
      consumeOnce ? true,
      resume ? null,
      ...
    }@args:
    let
      p = parts args;
      inherit (p) hostCommands;
      isMcpDaemon = mcpDaemonSocket != null;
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
      # point to the nix mode.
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
    scriptsCommand {
      inherit name;
      subcommand = "agent-sandbox";
      passArgs = true;

      settings = {
        inherit name;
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

        # The name of the sandbox, for the prompt of the shell (shellRc). The mode and
        # the profile, for the status line of the agents (agents.nix).
        setEnv =
          sandboxSettings.setEnv sandboxHome homeMode
          // {
            AGENT_SANDBOX_NAME = name;
          }
          // modeEnv { inherit mode profile; };

        access =
          if updateMode then
            "Update"
          else if homeMode then
            "Home"
          else
            "Project";

        javaNetwork = lib.getExe javaNetwork;
        resume = if updateMode || isMcpDaemon then null else formatResume resume;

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

        # Not in the home mode, which sends data only to the agent's API, nor in the
        # install sandbox or an MCP daemon sandbox. The open network asks nothing.
        approval =
          if !cfg.approvals.enable || homeMode || updateMode || openNetwork || isMcpDaemon then
            null
          else
            {
              receiver = lib.getExe (scriptsCommand {
                name = "${name}-approve";
                subcommand = "agent-approve";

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

                settings = {
                  commands = hostCommands;
                  timeout = hostCommandTimeout;

                  # Enough for the journal of a unit. The agent reads all of it.
                  outputLimit = 4 * 1024 * 1024;
                  shell = lib.getExe pkgs.dash;
                };
              });

              bin = "${hostCommandBin hostCommands}/bin";
              socket = sockets.hostCommand;
              answerWait = hostCommandWait;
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

        # Shared sandboxed MCP servers (shared-mcp.nix). Not in the home mode, the
        # install sandbox, or a daemon sandbox itself.
        sharedMcp =
          if cfg.sharedMcp == { } || homeMode || updateMode || isMcpDaemon then
            null
          else
            {
              receiver = lib.getExe sharedMcpHost;
              bin = "${sharedMcpClient}/bin";
              socket = sockets.sharedMcp;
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

  # The arguments of `sandboxed` for each mode of `<name>` (modes.nix), by the name of
  # the mode. The names of the commands (`<name>`, `<name>-<mode>`) are the names of
  # the sessions in nono's audit.
  sandboxModes =
    {
      name,
      spec,
      sandboxHome ? cfg.home,
      projectStore ? cfg.projectStore,
      agentName ? name,
      profile ? null,
    }:
    lib.mapAttrs (
      mode: m:
      spec
      // {
        name = if mode == "sandbox" then name else "${name}-${mode}";
        inherit
          agentName
          sandboxHome
          projectStore
          mode
          profile
          ;
        openNetwork = m.network == "open";
        homeMode = m.files == "home";
        nixDaemon = m.nix;
        systemMode = m.system;
        hostCommands = lib.optionalAttrs m.system cfg.systemCommands // cfg.sshCommands m.ssh;
        sshHosts = m.ssh;

        domains = access.merge [
          spec.domains
          m.domains
        ];
      }
    ) cfg.modes;

  # What agent-mode needs to know of a mode (`Capabilities` in agent-mode): from it,
  # agent-mode tells the danger of the mode and what it gives.
  capabilitiesOf = m: {
    files = if m.files == "home" then "Home" else "Project";
    network = if m.network == "open" then "Open" else "Listed";
    system = if m.system then "Shown" else "Hidden";
    nix = if m.nix then "Daemon" else "Off";
    domains = lib.attrNames m.domains;

    ssh = lib.mapAttrsToList (name: h: {
      inherit name;
      target = "${h.user}@${h.host}:${toString h.port}";
    }) m.ssh;
  };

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
          inherit name confirmation;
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

  # `<name>-mode <mode>`: starts `<name>` in a mode (agent-mode). The commands of the
  # modes are not in PATH. Each mode also has its access, for `--details`.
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
    in
    scriptsCommand {
      name = "${name}-mode";
      subcommand = "agent-mode";

      settings = {
        inherit name;

        modes =
          lib.mapAttrsToList
            (mode: args: {
              name = mode;
              inherit (cfg.modes.${mode}) use;
              program = lib.getExe (sandboxed args);
              capabilities = capabilitiesOf cfg.modes.${mode};
              access = accessOf args;
            })
            (sandboxModes {
              inherit
                name
                spec
                sandboxHome
                projectStore
                agentName
                profile
                ;
            });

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
      }
    else
      sandboxed
        (sandboxModes {
          inherit name spec;
          inherit (inst) sandboxHome projectStore profile;
        }).sandbox;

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
      };
    in
    lib.mapAttrsToList
      (mode: args: {
        name = mode;
        program = lib.getExe (sandboxed (args // { consumeOnce = false; }));
        files = if cfg.modes.${mode}.files == "home" then "Home" else "Project";
      })
      (sandboxModes {
        name = "agent-shell-${name}";
        agentName = name;
        inherit spec;
        inherit (inst) sandboxHome projectStore profile;
      })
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
        settings.views = shellViews;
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
    inherit (server) endpoint transport readyTimeout;
  }) cfg.sharedMcp;

  # Host-side supervisor for shared MCP servers, run by socat on `sockets.sharedMcp`.
  sharedMcpHost = scriptsCommand {
    name = "agent-mcp-host";
    subcommand = "agent-mcp-host";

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
      mcpProxy = lib.getExe cfg.mcpProxyPackage;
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
        The command of each mode (modes.nix) of each agent instance, by the instance's
        name and the mode's name: what `<name>-mode <mode>` starts. None for an instance
        that an outside sandbox contains.
      '';

      default = lib.mapAttrs (
        name: inst:
        lib.optionalAttrs (!inst.externallySandboxed) (
          lib.mapAttrs (_: sandboxed) (sandboxModes {
            inherit name;
            spec = cfg.agents.${inst.agent};
            inherit (inst) sandboxHome projectStore profile;
          })
        )
      ) cfg.agentInstances;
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
