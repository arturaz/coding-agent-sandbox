# The modes of the agents (`programs.agent-sandbox.modes`). `<agent>` starts the mode
# `sandbox`, and `<agent>-mode <mode>` (agent-mode) starts the others. A mode is a set
# of capabilities: the files (`files`), the network (`network`, `domains`), the
# commands that show the system (`system`), ssh to some hosts (`ssh`), and the Nix
# daemon (`nix`). This file
# sets the default modes and the rules between the capabilities. sandbox.nix makes the
# commands of each mode. agent-mode calculates the danger of a mode from its
# capabilities. The mode `unsandboxed` is not here: it has no sandbox
# (`allowUnsandboxed`, sandbox.nix). See docs/agent-sandbox.md.
{
  config,
  lib,
  ...
}:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };

  # A name that a person types: a mode (`<agent>-mode <name>`, also in the name of its
  # command), or a host of `ssh` (`ssh <name>`, the verb of host-commands.nix).
  namePattern = "[a-z][a-z0-9-]*";
  isName = name: builtins.match namePattern name != null;

  sshHost = types.submodule {
    options = {
      host = lib.mkOption {
        type = types.strMatching "[A-Za-z0-9][A-Za-z0-9.:-]*";
        description = "The address of the host: a DNS name, or an IPv4 or IPv6 address.";
      };

      user = lib.mkOption {
        type = types.strMatching "[a-z_][a-z0-9_.-]*";
        description = "The user on the host.";
      };

      port = lib.mkOption {
        type = types.port;
        default = 22;
        description = "The port of the host's ssh server.";
      };

      key = lib.mkOption {
        type = homePaths.type;

        description = ''
          The private key for this host (`~/<path>`), without a passphrase. Make a new
          key for each mode and host, not your own key. On the host, give it only
          what the agent needs (`restrict`, `command=` in `authorized_keys`). ssh runs
          outside the sandbox, thus the agent cannot read the key. It must be in a path
          of `homeHidden`, thus the home mode cannot read it either.
        '';
      };
    };
  };

  mode = types.submodule {
    options = {
      use = lib.mkOption {
        type = types.strMatching "[^\n]+[.]";

        description = ''
          When to use the mode, for `<agent>-mode --help`: a sentence that ends with a
          period.
        '';
      };

      files = lib.mkOption {
        type = types.enum [
          "project"
          "home"
        ];

        default = "project";

        description = ''
          The files that the agent reads: `project`, the project (read-write); `home`,
          all of the user's home (read-only), but not `homeHidden`. With `home`, the
          agent reaches only its own domains that do not send data to other persons:
          no other domains, no TCP servers, no ssh, not the Nix daemon (`nix`).
        '';
      };

      network = lib.mkOption {
        type = types.enum [
          "listed"
          "open"
        ];

        default = "listed";

        description = ''
          The network that the agent reaches: `listed`, only the domains of all agents,
          its own and `domains`; `open`, all of the network. With `open`, the agent can
          send the project to any server.
        '';
      };

      domains = lib.mkOption {
        type = access.type;
        default = { };

        description = ''
          More domains for this mode only, as `programs.agent-sandbox.domains`. The
          requests of a domain join the requests that the agent has for it.
        '';
      };

      system = lib.mkOption {
        type = types.bool;
        default = false;

        description = ''
          Whether the agent runs the commands that show the system, outside the sandbox
          (host-commands.nix): `systemctl status`, `journalctl`, `ps`, ... On Linux,
          the sandbox also shows `/var/log` read-only (`systemModePaths` in
          sandbox-settings.nix).
        '';
      };

      nix = lib.mkOption {
        type = types.bool;
        default = false;

        description = ''
          Whether the agent connects to the Nix daemon: `nix build`, `nix develop`,
          `nix flake check`. Without it, the Nix commands that need the store fail.
          The daemon builds outside the sandbox, as root, with all of the network: a
          fixed-output derivation downloads any URL, and on macOS each build has the
          network by default. Thus the agent can send the project to any server
          through a build, and such a mode has the danger `high`.
        '';
      };

      ssh = lib.mkOption {
        type = types.attrsOf sshHost;
        default = { };

        description = ''
          The hosts that the agent reaches with ssh, by the name that it types: `ssh
          <name> <command>`. ssh runs outside the sandbox, with the host's `key`, and
          the agent cannot give it options. The agent runs any command on the host, as
          `user`. Thus such a mode has the danger `high`.
        '';

        example = lib.literalExpression ''
          {
            web = {
              host = "web.example.org";
              user = "agent";
              key = "~/.ssh/agent-sandbox/deploy-web";
            };
          }
        '';
      };
    };
  };

  # The rules of one mode: `<what> is <why>.` for each rule that it does not obey.
  modeErrors =
    name: m:
    let
      at = "programs.agent-sandbox.modes.${name}";

      hidden = key: lib.any (h: lib.hasPrefix "~/${h}/" key) cfg.homeHidden;
    in
    lib.optional (!isName name) "${at}: the name of a mode must match ${namePattern}."
    ++ lib.optional (
      name == "unsandboxed"
    ) "${at}: unsandboxed is the mode without the sandbox (programs.agent-sandbox.allowUnsandboxed)."
    # `<agent>` and the VS Code extension start this mode. Give more to a mode of its
    # own, which the user starts only when the work needs it.
    ++
      lib.optional
        (name == "sandbox" && (m.files != "project" || m.network != "listed" || m.ssh != { } || m.nix))
        "${at}: the mode that the agent's command starts must have files = \"project\", network = \"listed\", no ssh and nix = false. Make a mode of its own for more."
    # The home mode sends what it reads only to the agent's API.
    ++
      lib.optional
        (m.files == "home" && (m.network != "listed" || m.domains != { } || m.ssh != { } || m.nix))
        "${at}: with files = \"home\", the agent reads all of your home. Thus it gets no other network: network = \"listed\", no domains, no ssh, nix = false."
    ++ lib.concatLists (
      lib.mapAttrsToList (
        host: h:
        lib.optional (!isName host) "${at}.ssh.${host}: the name of a host must match ${namePattern}."
        ++
          lib.optional (!hidden h.key)
            "${at}.ssh.${host}.key: ${h.key} must be in a path of programs.agent-sandbox.homeHidden (for example ~/.ssh), thus the home mode does not show it."
      ) m.ssh
    );
in
{
  options.programs.agent-sandbox.modes = lib.mkOption {
    type = types.attrsOf mode;

    description = ''
      The modes of the agents, by name: `<agent>-mode <name>` starts one. `sandbox` is
      the mode of `<agent>` itself. The definitions merge with the default modes
      (`sandbox`, `open-network`, `nix`, `system`, `home`), thus a new name adds a mode.
      `<agent>-mode --help` shows the danger of each mode, from its capabilities.
    '';

    example = lib.literalExpression ''
      {
        deploy-web = {
          use = "a deploy to web.example.org.";
          domains."api.example.org" = coding-agent-sandbox.lib.access.readOnly;
          ssh.web = {
            host = "web.example.org";
            user = "agent";
            key = "~/.ssh/agent-sandbox/deploy-web";
          };
        };
      }
    '';
  };

  config.programs.agent-sandbox = {
    modes = {
      sandbox.use = "most work.";

      # The open network sends data anywhere already, thus the daemon adds no way out.
      open-network = {
        network = "open";
        nix = true;
        use = "the login, or a download from a domain that the list does not have.";
      };

      nix = {
        nix = true;
        use = "work on a Nix project: nix build, nix develop, nix flake check.";
      };

      system = {
        system = true;
        use = "a service that fails, or a full disk.";
      };

      home = {
        files = "home";
        system = true;
        use = ''questions about your home, for example "what can I clean up?". Start it in your home.'';
      };
    };

    assertions = [
      {
        assertion = cfg.modes ? sandbox;
        message = "programs.agent-sandbox.modes: the mode sandbox is not there. The agent's command starts it.";
      }
    ]
    ++ map (message: {
      assertion = false;
      inherit message;
    }) (lib.concatLists (lib.mapAttrsToList modeErrors cfg.modes));
  };
}
