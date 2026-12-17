# How nono runs the agent (`programs.agent-sandbox.nonoProfile`).
#
# On Linux, nono runs inside bubblewrap. bubblewrap already decides which files the
# agent sees, so nono gives it all of them, and agent-sandbox adds the project. nono's
# own part is the network:
# - Listed: the agent has only loopback (`isolate`). It reaches the internet only
#   through nono's proxy, which allows only the domains of all agents and the agent's
#   own (sandbox-settings.nix). No DNS, no other protocols.
# - Open (a mode with `--open`): the proxy allows all domains, and nono does not
#   limit the network (agent-sandbox runs it with `--sandbox-policy external`). Programs
#   that do not use the proxy (Java's) connect directly.
#
# On macOS, nono alone is the sandbox (Seatbelt). Its base profile lets the agent read
# the system's directories, and refuses the rest. This profile gives the agent its home,
# and agent-sandbox gives it the project and `readOnly`. Seatbelt lets the agent connect
# only to nono's proxy (both with Listed and Open) and to the forwarded ports.
# `seatbeltRules` add what bubblewrap does on Linux.
#
# The home mode (`home`): the agent reads the user's home, but not the paths in
# `home.hidden`. It reaches only its own domains that do not send data to other
# persons (`homeDomains`), not the domains of all agents. On Linux, bubblewrap hides
# these paths. On macOS, this profile refuses them.
#
# Only with `nixDaemon` (a mode with `nix`, modes.nix), the agent connects to the Nix
# daemon. The daemon builds outside the sandbox, with all of the network.
#
# The paths of the user's home are `~` and `~/<path>` (home-paths.nix). Before each
# start, agent-sandbox writes the profile with the user's home in their place
# (`profileInHome`).
{
  config,
  lib,
  pkgs,
  ...
}:
let
  cfg = config.programs.agent-sandbox;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };

  inherit (pkgs.stdenv.hostPlatform) isDarwin;

  # macOS: Seatbelt rules after nono's own. The last rule that matches decides.
  seatbeltRules = [
    # git runs what these say outside the sandbox (`projectReadOnly`). Seatbelt cannot
    # give one project's paths in a static profile, thus these match in every
    # directory. The agent also cannot rename or delete the directory that has them
    # (.git): then it could put a new one in its place.
    "(deny file-write* ${
      lib.concatMapStringsSep " " (
        p: ''(regex #"/${lib.escapeRegex p}(/|$)")''
      ) sandboxSettings.projectReadOnly
    })"
    "(deny file-write-unlink ${
      lib.concatMapStringsSep " " (d: ''(regex #"/${lib.escapeRegex d}$")'') (
        lib.unique (map dirOf sandboxSettings.projectReadOnly)
      )
    })"

    # Also the directory itself: the agent cannot make it when it does not exist
    # (`projectFixedDirs`).
    "(deny file-write* ${
      lib.concatMapStringsSep " " (
        d: ''(regex #"/${lib.escapeRegex d}(/|$)")''
      ) sandboxSettings.projectFixedDirs
    })"

    # nono's base profile lets the agent look up all Mach services, except the
    # keychain's. Through these, it could start a program outside the sandbox
    # (LaunchServices: `open -a`), or read the clipboard (the pasteboard).
    ''(deny mach-lookup (global-name "com.apple.coreservices.launchservicesd") (global-name "com.apple.lsd.mapdb") (global-name "com.apple.lsd.modifydb") (global-name "com.apple.pasteboard.1"))''

    # Apple events let it control other programs (osascript: Terminal's `do script`).
    "(deny appleevent-send)"

    # A GraalVM native program (scala-cli) opens a named POSIX semaphore for its signal
    # handlers when it starts (`/cSunMiscSignal-<pid>`). Without it, the program stops.
    # Only names with this prefix: a semaphore of another program stays out of reach.
    ''(allow ipc-posix-sem (ipc-posix-name-prefix "/cSunMiscSignal-"))''

    # The processes. With nono's profile, the agent lists all processes of the user and
    # the system, also the processes outside the sandbox, with their command lines
    # (`pgrep -lf`). A command line can have a token. There are three ways to get them,
    # and these rules close each. The agent inspects only itself and the processes of
    # its sandbox, and it cannot list PIDs. `ps` and `pgrep` fail.
    #
    # 1. sysctl: nono lets the agent read all sysctls. These rules refuse the lists
    #    (`kern.proc.all`, `kern.proc.uid.<uid>`, ...). As in Apple's App Sandbox
    #    (container.sb), the agent still reads one process from its PID
    #    (`kern.proc.pid.<pid>`: the name, the user, the parent). Seatbelt names a sysctl
    #    by its MIB path, thus the prefixes.
    ''(deny sysctl-read (sysctl-name-prefix "kern.proc."))''
    ''(allow sysctl-read (sysctl-name-prefix "kern.proc.pid."))''

    # 2. libproc (`proc_listallpids`, `proc_pidinfo`, `proc_pidpath`) and the command
    #    lines (`kern.procargs2`): Seatbelt checks these as `process-info`, and nono's
    #    profile allows it for all processes.
    "(deny process-info*)"
    "(allow process-info* (target self))"
    "(allow process-info* (target same-sandbox))"

    # 3. sysmond: macOS's `pgrep`, `ps` and `top` ask this daemon outside the sandbox,
    #    and it sends the data of all processes.
    ''(deny mach-lookup (global-name "com.apple.sysmond"))''

    # nono's base profile lets the agent read all of /private/var and /private/tmp. The
    # user's temporary directory of macOS (`/private/var/folders/<x>/<y>/T`) and /tmp
    # have the files of the user's other programs. The agent's TMPDIR is in its home
    # (`darwinTmp` in sandbox-settings.nix). Only the data: the agent still sees that a
    # path exists. Not nono's own paths in /tmp (`nono-*`): nono can put the certificate
    # authority of its proxy there, and the agent must read it. Not scala-cli's
    # script (the next rule). A later `allow` does not change a `deny` of a path, thus
    # these rules do not match the exceptions. A project in /tmp does not work.
    ''(deny file-read-data (require-all (regex #"^/private/var/folders/[^/]+/[^/]+/T(/|$)") (require-not (regex #"/T/start-bloop[0-9]+\.sh$"))))''
    ''(deny file-read-data (require-all (subpath "/private/tmp") (require-not (regex #"^/private/tmp/nono-"))))''

    # scala-cli (a GraalVM native program) writes the script that starts its Bloop
    # server into the user's temporary directory of macOS, and runs it. It ignores
    # TMPDIR and java.io.tmpdir there. Only files with this name: the agent cannot list
    # the directory, the names have a random number, and scala-cli makes a new file
    # each time (it does not use a file that is there). Thus the agent cannot change a
    # script that the user's own scala-cli runs. The rule before this one does not
    # refuse these files. Remove both when scala-cli uses TMPDIR.
    ''(allow file-read* file-write* process-exec (regex #"^/private/var/folders/[^/]+/[^/]+/T/start-bloop[0-9]+\.sh$"))''
  ];

  # A server of `tcp` (sandbox-settings.nix): `<host>:<port>`, or
  # `[<IPv6 address>]:<port>`. Its port, or null when the text is not one.
  serverPort =
    server:
    let
      parts = builtins.match "(\\[[0-9a-fA-F:.]+]|[a-z0-9-]+([.][a-z0-9-]+)*):([0-9]{1,5})" server;
      port = lib.toInt (lib.last parts);
    in
    if parts != null && port >= 1 && port <= 65535 then port else null;

  badServer = server: "programs.agent-sandbox.tcp.\"${server}\" is not \"<host>:<port>\".";

  agentDomains = lib.concatMap lib.attrNames (map (a: a.domains) (lib.attrValues cfg.activeAgents));
  modeDomains = lib.concatMap (m: lib.attrNames m.domains) (lib.attrValues cfg.modes);
  sharedMcpDomains = lib.concatMap (s: lib.attrNames s.domains) (lib.attrValues cfg.sharedMcp);
  allDomains = lib.attrNames cfg.domains ++ agentDomains ++ modeDomains ++ sharedMcpDomains;
in
{
  options.programs.agent-sandbox.domains = lib.mkOption {
    type = access.type;
    default = { };

    description = ''
      The network domains that all agents reach, each with the requests that nono's
      proxy lets through (`allow`, `readOnly` and `any` in lib.nix). Each domain is a
      way for an agent to send data out, with a token of its own. Thus give only the
      requests that the agents need. The presets (presets.nix) add domains, and the
      definitions merge: the requests of a domain join.
    '';
  };

  options.programs.agent-sandbox.tunnels = lib.mkOption {
    type = lib.types.listOf (lib.types.strMatching access.domainRegex);
    default = [ ];

    description = ''
      The domains whose HTTPS traffic nono's proxy does not decrypt. The proxy sends
      the TLS connection to the domain as it is (a tunnel). Thus it cannot see the
      requests, and the request rules of the domain do not apply: the agent can send
      all requests to it. Use a tunnel only for a program that cannot trust the
      proxy's CA, and only to a domain where the agent cannot send data to a person
      other than the user. A tunnel does not add a domain: a session gets it only when
      it reaches the domain (`domains`, or the domains of an agent, a mode or a shared
      MCP server). The preset `mill` adds one.
    '';
  };

  options.programs.agent-sandbox.tcp = lib.mkOption {
    default = { };

    description = ''
      The TCP servers that all agents reach without HTTP (a database, IRC, ...), each as
      `"<host>:<port>"` (an IPv6 address in brackets: `"[fd00::5]:5432"`). The agent
      has no route out of the sandbox. Thus it connects to 127.0.0.1:<localPort>, and
      socat outside the sandbox connects to the server (`Forwarding` in agent-sandbox).
      Each server is a way for an agent to send data out, as a domain is. With the open
      network, the agent connects to the server directly. For example:
      `"db.lan:5432" = { };` or `"irc.example.org:6697".localPort = 16697;`.
    '';

    type = lib.types.attrsOf (
      lib.types.submodule (
        { name, ... }:
        {
          options.localPort = lib.mkOption {
            # A port below 1024 needs a capability that the agent does not have.
            type = lib.types.ints.between 1024 65535;
            default = lib.throwIf (serverPort name == null) (badServer name) (serverPort name);
            defaultText = lib.literalMD "the server's port";

            description = ''
              The port on the agent's 127.0.0.1 that connects to the server.
            '';
          };
        }
      )
    );
  };

  options.programs.agent-sandbox.proxyDomains = lib.mkOption {
    type = lib.types.functionTo (lib.types.nullOr access.type);
    internal = true;
    readOnly = true;

    description = ''
      The domains that nono's proxy lets an agent reach, from the agent's own `domains`,
      `openNetwork` and `homeMode`: null for all domains. With `homeMode` (the home
      mode, `network = "api"` and the install sandbox), not the domains of all agents.
    '';

    default =
      {
        domains,
        openNetwork,
        homeMode,
      }:
      if openNetwork then
        null
      else if homeMode then
        domains
      else
        access.merge [
          cfg.domains
          domains
        ];
  };

  options.programs.agent-sandbox.nonoProfile = lib.mkOption {
    type = lib.types.functionTo lib.types.attrs;
    internal = true;
    readOnly = true;

    description = ''
      nono's profile for an agent in the sandbox, from the agent's own domains
      (`programs.agent-sandbox.agents.<n>.domains`) and `openNetwork`. With `home` (the `-home`
      commands), the agent reads the user's home, except the paths in `home.hidden`,
      and reaches only `domains`. With `apiNetwork` (`network = "api"`) and
      `updateMode` (the install sandbox), it also reaches only `domains`. With `nixDaemon`, it connects to the Nix daemon. With
      `systemMode`, it also reads `systemModePaths` on Linux. On macOS, the agent
      cannot change the files in `fixed`
      and the directories in `fixedDirs` (relative to the agents' home,
      `agents.<n>.fixedFiles`, `installs`). On Linux, bubblewrap keeps them read-only.
    '';

    default =
      {
        domains,
        openNetwork,
        sandboxHome ? cfg.home,
        home ? null,
        fixed ? [ ],
        fixedDirs ? [ ],
        apiNetwork ? false,
        updateMode ? false,
        nixDaemon ? false,
        systemMode ? false,
        daemonMode ? false,
      }:
      let
        homeMode = home != null;

        # macOS: the agent cannot change the files of `fixed`, nor what is in the
        # directories of `fixedDirs`. The agent also cannot rename or delete a
        # directory that has them: then it could put a new one in its place. Seatbelt
        # cannot give a path of the user's home in a static profile, thus these match
        # after any home.
        inAgentsHome = path: lib.escapeRegex "${homePaths.relative sandboxHome}/${path}";
        fixedRegex = path: ''(regex #"^/.+/${inAgentsHome path}$")'';
        fixedTreeRegex = path: ''(regex #"^/.+/${inAgentsHome path}(/|$)")'';
        fixedParents = lib.unique (
          lib.concatMap (
            path:
            let
              parts = lib.init (lib.splitString "/" path);
            in
            lib.genList (n: lib.concatStringsSep "/" (lib.take (n + 1) parts)) (lib.length parts)
          ) (fixed ++ fixedDirs)
        );
        fixedRules =
          lib.optional (fixed != [ ]) "(deny file-write* ${lib.concatMapStringsSep " " fixedRegex fixed})"
          ++
            lib.optional (fixedDirs != [ ])
              "(deny file-write* ${lib.concatMapStringsSep " " fixedTreeRegex fixedDirs})"
          ++
            lib.optional (fixedParents != [ ])
              "(deny file-write-unlink ${lib.concatMapStringsSep " " fixedRegex fixedParents})";

        # Not the domains of all agents with `apiNetwork`, in the home mode and in the
        # install sandbox.
        proxyDomains = cfg.proxyDomains {
          inherit domains openNetwork;
          homeMode = homeMode || apiNetwork || updateMode;
        };
        allowDomain = if proxyDomains == null then [ "*" ] else access.render cfg.tunnels proxyDomains;

        # The agent's home: in the home mode not the user's, which is read-only.
        agentHome = sandboxSettings.agentHome sandboxHome homeMode;

        isolate = lib.optionalAttrs (!openNetwork) {
          linux.isolate = {
            network = true;

            # TCP on the loopback of the agent's own network namespace. The host's
            # loopback stays out of reach. agent-sandbox's socat listens there for each
            # forwarded port (`forwardPorts`). The agents' own servers and tests on
            # 127.0.0.1 work too.
            loopback = true;
          };
        };

        linuxProfile = {
          filesystem = {
            allow = [
              agentHome
              "/tmp"
              "/dev"
            ]
            ++ lib.optional daemonMode cfg.forwardedPortsDir;

            # bubblewrap shows the user's home read-only.
            read =
              sandboxSettings.systemPaths
              ++ lib.optionals systemMode sandboxSettings.systemModePaths
              ++ [ "/proc" ]
              ++ lib.optional homeMode "~";

            # The agent connects to the sockets of the forwarded ports (`forwardPorts`).
            unix_socket_dir = [ cfg.forwardedPortsDir ];
          };

          # agent-sandbox gives nono a home of its own. The agent gets the real one. In
          # the home mode, the user's home is read-only, thus the agent's settings,
          # data, caches and state go into its own home. Not the user's XDG_STATE_HOME:
          # agent-sandbox gives nono its own. Thus the agent gets the default.
          environment.set_vars =
            if homeMode then
              {
                HOME = agentHome;
                XDG_CONFIG_HOME = "${agentHome}/.config";
                XDG_DATA_HOME = "${agentHome}/.local/share";
                XDG_CACHE_HOME = "${agentHome}/.cache";
                XDG_STATE_HOME = "${agentHome}/.local/state";
              }
            else
              {
                HOME = "~";
                XDG_STATE_HOME = "~/.local/state";
              };
        }
        // isolate;

        darwinProfile = {
          filesystem = {
            allow = [
              sandboxHome

              # /dev/null, /dev/tty. Without nono's group `system_write_macos`.
              "/dev"
            ];

            # Seatbelt also refuses the Unix sockets that a rule does not give. `nix
            # build` connects to the Nix daemon's. Only with `nixDaemon`.
            unix_socket_dir = lib.optional nixDaemon "/nix/var/nix/daemon-socket";

            # The sockets of the agent's own programs, for example scala-cli's Bloop
            # server. These programs run in the sandbox, and the directories are in the
            # agent's home.
            unix_socket_subtree_bind = sandboxSettings.darwinSocketDirs sandboxHome;
          }
          // lib.optionalAttrs homeMode {
            read = [ "~" ];
            deny = home.hidden;
          };

          groups.exclude = [
            # It lets the agent write to /tmp and to the user's TMPDIR, which the user's
            # other programs use. The agent's TMPDIR is in its home (`Backend.Seatbelt`).
            "system_write_macos"

            # The user's own ~/.local/bin and the like: not the agent's.
            "user_tools"
          ];

          # The agent's home is `cfg.home`. In it, nono keeps .nono from the agent.
          allow_parent_of_protected = true;

          # nono's own state directory (agent-sandbox gives it to nono).
          environment.deny_vars = [ "XDG_STATE_HOME" ];

          unsafe_macos_seatbelt_rules = seatbeltRules ++ fixedRules;
        };
      in
      # As data, not a file: the settings of a mode hold it in parts, and agent-sandbox
      # writes the profile of the session (`Main.profileInHome`).
      {
        meta.name = "agent-network";
        network.allow_domain = allowDomain;
      }
      // (if isDarwin then darwinProfile else linuxProfile);
  };

  config.programs.agent-sandbox.assertions =
    map (domain: {
      assertion = builtins.match access.domainRegex domain != null;
      message = "programs.agent-sandbox: ${domain} is not a domain name.";
    }) allDomains
    # A tunnel only changes how the proxy passes a domain that a session reaches.
    ++ map (domain: {
      assertion = lib.elem domain allDomains;
      message = "programs.agent-sandbox.tunnels: no session reaches ${domain}. Add it to `domains`, or to the domains of an agent, a mode or a shared MCP server.";
    }) cfg.tunnels
    ++ map (domain: {
      assertion = !(cfg.domains ? ${domain});
      message = "programs.agent-sandbox: ${domain} is in `domains` and in the domains of an agent.";
    }) agentDomains
    ++ map (server: {
      assertion = serverPort server != null;
      message = badServer server;
    }) (lib.attrNames cfg.tcp)
    ++ lib.mapAttrsToList (localPort: servers: {
      assertion = lib.length servers == 1;
      message = "programs.agent-sandbox.tcp: ${
        lib.concatMapStringsSep ", " (s: s.name) servers
      } have the same localPort ${localPort}.";
    }) (lib.groupBy (s: toString s.value.localPort) (lib.attrsToList cfg.tcp));
}
