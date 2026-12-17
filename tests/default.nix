# The flake's checks (`nix flake check`): the package, a Home Manager home, a team's
# settings, the flags of the default modes and the parts of their settings, the tunnel
# of the team in nono's profile, settings that must fail, git over ssh through
# agent-git-ssh (git-ssh.nix), and on Linux a VM that runs the sandbox (vm.nix), one
# for the Streamable HTTP MCP bridge (mcp-bridge.nix), and one for nono's patch
# fallback-route.patch (nono-fallback.nix).
{
  pkgs,
  home-manager,
  mkAgentSandbox,
  self,
}:
let
  inherit (pkgs) lib;
  inherit (pkgs.stdenv.hostPlatform) isLinux system;
  access = self.lib.access;

  # The settings of a team: other domains, a tunnel (the preset `mill`), a TCP server, a
  # git repository over ssh, a path to read and one to hide, modes of its own (one with
  # ssh), a flag of its own, the images of the clipboard, rules of commands on remote
  # hosts, and only Claude Code.
  team = {
    programs.agent-sandbox = {
      presets.nixCache = false;
      presets.mill = true;
      domains."gitlab.example.com" = access.readOnly;
      tcp."db.example.com:5432" = { };
      gitReadOnlyRepos."gitlab.example.com/team/flake-input.git" = { };
      readOnly = [ "~/.config/team-tool" ];
      homeHidden = [ ".config/team-secrets" ];
      enabledAgents = [ "claude" ];
      clipboardImages = true;
      sharedMcp.demo.command = [ "true" ];

      approvals.ssh.rules.claude = {
        "*".allow = [
          [
            "docker"
            "logs"
            "--tail"
            "*"
            "*"
          ]
        ];

        "web.example.com".deny = [
          [
            "sudo"
            "**"
          ]
        ];
      };

      approvals.scp.rules.claude = {
        "web.example.com".allow = [
          {
            direction = "download";
            recursive = true;
            local = "/home/me/project/**";
            remote = "/var/log/nginx";
          }
        ];

        "*".deny = [
          {
            direction = "upload";
            local = "/**";
            remote = "~/.ssh/**";
          }
        ];
      };

      modes.deploy = {
        use = "a deploy of the team's service.";
        domains."registry.example.com" = access.readOnly;
        system = true;

        ssh.web = {
          host = "web.example.com";
          user = "agent";
          key = "~/.ssh/agent-sandbox/deploy-web";
        };
      };

      # A mode with the open network, and a flag of its own that takes it back to the
      # listed domains.
      modes.research = {
        use = "research on the web.";
        network = "open";
      };

      flags.listed = {
        option = "network";
        value = "listed";
        gives = "only the listed domains.";
        note = "The agent cannot send the project to other servers.";
      };
    };
  };

  # The modules of settings with all agents. Without them, the settings fail only for
  # the missing `enabledAgents`.
  withAllAgents = module: [
    self.lib.allAgents
    module
  ];

  # Settings that the evaluation must refuse (as lists of modules), each with what is
  # wrong.
  wrong = {
    "no enabledAgents" = [ ];

    "an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.enabledAgents = [ "not-an-agent" ];
    };

    "an agent resume flag with spaces" = withAllAgents {
      programs.agent-sandbox.agents.claude.resume.flag = "--resume foo";
    };

    "a domain that is not a name" = withAllAgents {
      programs.agent-sandbox.domains."Not_A_Domain" = access.readOnly;
    };

    "an approval rule for an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.approvals.rules.not-an-agent."example.com:443".allow = [ { } ];
    };

    "an approval rule for agent-shell" = withAllAgents {
      programs.agent-sandbox.approvals.rules.agent-shell."example.com:443".allow = [ { } ];
    };

    "a directory approval rule for agent-shell" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.agent-shell.allProjects.readOnly = [ "~/work" ];
    };

    "an approval rule without a port" = withAllAgents {
      programs.agent-sandbox.approvals.rules.claude."example.com".allow = [ { } ];
    };

    "an approval rule with a path and no method" = withAllAgents {
      programs.agent-sandbox.approvals.rules.claude."example.com:443".allow = [ { path = "/v1/**"; } ];
    };

    "an approval rule with ** in a segment" = withAllAgents {
      programs.agent-sandbox.approvals.rules.claude."example.com:443".deny = [
        {
          method = "GET";
          path = "/v1**";
        }
      ];
    };

    "a directory approval rule for an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.not-an-agent.allProjects.readOnly = [ "~/work" ];
    };

    "a directory approval rule with /" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readOnly = [ "/" ];
    };

    "a directory approval rule with ~" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readOnly = [ "~" ];
    };

    "a directory approval rule with .." = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readOnly = [ "~/../etc" ];
    };

    "a directory approval rule inside homeHidden" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readOnly = [ "~/.ssh" ];
    };

    "a directory approval rule inside stateDir" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readOnly = [
        "~/.local/state/agent-sandbox"
      ];
    };

    "a read-write directory approval rule over a system directory" = withAllAgents {
      programs.agent-sandbox.approvals.dirs.rules.claude.allProjects.readWrite = [ "/etc" ];
    };

    "an ssh approval rule for an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.not-an-agent."*".allow = [ [ "uptime" ] ];
    };

    "an ssh approval rule for a host that is not a host" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."-oProxyCommand=x".allow = [ [ "uptime" ] ];
    };

    "an ssh approval rule with a wildcard as the command" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."*".allow = [ [ "*" ] ];
    };

    "an ssh approval rule with a path as the command" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."*".allow = [ [ "/bin/sh" ] ];
    };

    "an ssh approval rule with ** before the last word" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."*".allow = [
        [
          "docker"
          "**"
          "logs"
        ]
      ];
    };

    "an ssh approval rule without words" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."*".deny = [ [ ] ];
    };

    "an ssh approval rule with a new line" = withAllAgents {
      programs.agent-sandbox.approvals.ssh.rules.claude."*".allow = [
        [
          "echo"
          "a\nb"
        ]
      ];
    };

    "an scp approval rule for an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.not-an-agent."*".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "~/x";
        }
      ];
    };

    "an scp approval rule for a host that is not a host" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."-oProxyCommand=x".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "~/x";
        }
      ];
    };

    "an scp approval rule with a relative local path" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."*".allow = [
        {
          direction = "download";
          local = "project/**";
          remote = "~/x";
        }
      ];
    };

    "an scp approval rule with a .. part" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."*".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "~/x/../.ssh";
        }
      ];
    };

    "an scp approval rule with ** in a part" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."*".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "/var/log**";
        }
      ];
    };

    "an scp approval rule with another glob character" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."*".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "/var/log/?";
        }
      ];
    };

    "an scp approval rule with a remote path of another user" = withAllAgents {
      programs.agent-sandbox.approvals.scp.rules.claude."*".allow = [
        {
          direction = "download";
          local = "/home/me/**";
          remote = "~root/x";
        }
      ];
    };

    "a TCP server without a valid port" = withAllAgents {
      programs.agent-sandbox.tcp."db:99999" = { };
    };

    "an absolute path to read" = withAllAgents {
      programs.agent-sandbox.readOnly = [ "/etc/shadow" ];
    };

    "the agents' home over the unsandboxed installs" = withAllAgents {
      programs.agent-sandbox.home = "~/.local/share";
    };

    "a fixed file outside the agents' home" = withAllAgents {
      programs.agent-sandbox.agents.claude.fixedFiles."../.bashrc" = "";
    };

    "a safe project setting that is not true" = withAllAgents {
      programs.agent-sandbox.agents.claude.safeProjectSettings.".mcp.json".mcpServers = false;
    };

    "trustedLinks that is not in the user's home" = withAllAgents {
      programs.agent-sandbox.trustedLinks = "/nix/var/trusted";
    };

    "a summarized directory that is not watched" = withAllAgents {
      programs.agent-sandbox.agents.claude.watched.summarized.".claude/plugins" = "Not watched.";
    };

    "an ignored file that is not watched" = withAllAgents {
      programs.agent-sandbox.agents.claude.watched.ignore = [ ".claude/plugins/x" ];
    };

    "an ignoreJson path that is not watched" = withAllAgents {
      programs.agent-sandbox.agents.claude.watched.ignoreJson.".claude/plugins/manifest.json" = [
        [ "a" ]
      ];
    };

    "an ignoreJson entry with an empty key path" = withAllAgents {
      programs.agent-sandbox.agents.claude.watched.ignoreJson.".claude/skills/synced/*/manifest.json" = [
        [ ]
      ];
    };

    "a tunnel to a domain that no session reaches" = withAllAgents {
      programs.agent-sandbox.tunnels = [ "maven.example.com" ];
    };

    "a tunnel that is not a domain name" = withAllAgents {
      programs.agent-sandbox.tunnels = [ "Not_A_Domain" ];
    };

    "a domain of all agents that an agent has too" = withAllAgents {
      programs.agent-sandbox.domains."api.anthropic.com" = access.readOnly;
    };

    "a mode whose name is not a word" = withAllAgents {
      programs.agent-sandbox.modes."Deploy Web".use = "a deploy.";
    };

    "a mode without use" = withAllAgents {
      programs.agent-sandbox.modes.deploy = { };
    };

    "a mode with the name unsandboxed" = withAllAgents {
      programs.agent-sandbox.modes.unsandboxed.use = "all.";
    };

    "a shared MCP server with a bad name" = withAllAgents {
      programs.agent-sandbox.sharedMcp."Bad Name".command = [ "true" ];
    };

    "a shared MCP server with a bad endpoint" = withAllAgents {
      programs.agent-sandbox.sharedMcp.demo = {
        command = [ "true" ];
        endpoint = "no-slash";
      };
    };

    "a shared MCP server with removed transport" = withAllAgents {
      programs.agent-sandbox.sharedMcp.demo = {
        command = [ "true" ];
        transport = "sse";
      };
    };

    "the removed mcpProxyPackage option" = withAllAgents {
      programs.agent-sandbox.mcpProxyPackage = pkgs.hello;
    };

    "no mode sandbox" = withAllAgents {
      programs.agent-sandbox.modes = lib.mkForce { other.use = "other work."; };
    };

    "the mode sandbox with all of the network" = withAllAgents {
      programs.agent-sandbox.modes.sandbox.network = "open";
    };

    "the mode sandbox with the Nix daemon" = withAllAgents {
      programs.agent-sandbox.modes.sandbox.nix = true;
    };

    "the home mode with the Nix daemon" = withAllAgents {
      programs.agent-sandbox.modes.home.nix = true;
    };

    "the home mode with a domain" = withAllAgents {
      programs.agent-sandbox.modes.home.domains."gitlab.example.com" = access.readOnly;
    };

    "a mode with only the API and the Nix daemon" = withAllAgents {
      programs.agent-sandbox.modes.review = {
        use = "a review.";
        network = "api";
        nix = true;
      };
    };

    "a flag with the name of an option of the commands" = withAllAgents {
      programs.agent-sandbox.flags.details = {
        option = "nix";
        value = true;
        gives = "the Nix daemon.";
        note = "A build reaches all of the network.";
      };
    };

    "a flag with a value of another option" = withAllAgents {
      programs.agent-sandbox.flags.lan = {
        option = "network";
        value = true;
        gives = "the network.";
        note = "It reaches all.";
      };
    };

    "a flag that gives the home" = withAllAgents {
      programs.agent-sandbox.flags.home = {
        option = "files";
        value = "home";
        gives = "your home.";
        note = "It reads all of it.";
      };
    };

    "a mode with only the API and a domain" = withAllAgents {
      programs.agent-sandbox.modes.review = {
        use = "a review.";
        network = "api";
        domains."gitlab.example.com" = access.readOnly;
      };
    };

    "a mode with a domain that is not a name" = withAllAgents {
      programs.agent-sandbox.modes.deploy = {
        use = "a deploy.";
        domains."Not_A_Domain" = access.readOnly;
      };
    };

    "an ssh key that the home mode shows" = withAllAgents {
      programs.agent-sandbox.modes.deploy = {
        use = "a deploy.";
        ssh.web = {
          host = "web.example.org";
          user = "agent";
          key = "~/keys/web";
        };
      };
    };

    "an ssh host whose name is not a word" = withAllAgents {
      programs.agent-sandbox.modes.deploy = {
        use = "a deploy.";
        ssh."-oProxyCommand=x" = {
          host = "web.example.org";
          user = "agent";
          key = "~/.ssh/web";
        };
      };
    };

    "an ssh user with a space" = withAllAgents {
      programs.agent-sandbox.modes.deploy = {
        use = "a deploy.";
        ssh.web = {
          host = "web.example.org";
          user = "agent x";
          key = "~/.ssh/web";
        };
      };
    };

    "a profile for an agent that does not exist" = withAllAgents {
      programs.agent-sandbox.profiles.not-an-agent.work.default = true;
    };

    "a profile whose name is not a word" = withAllAgents {
      programs.agent-sandbox.profiles.claude."Work Profile".default = true;
    };

    "a profile with a reserved name" = withAllAgents {
      programs.agent-sandbox.profiles.claude.mode.default = true;
    };

    "profiles with no default" = withAllAgents {
      programs.agent-sandbox.profiles.claude = {
        personal = { };
        work = { };
      };
    };

    "profiles with two defaults" = withAllAgents {
      programs.agent-sandbox.profiles.claude = {
        personal.default = true;
        work.default = true;
      };
    };

    "an externally sandboxed profile for an agent without unsandboxed" = withAllAgents {
      programs.agent-sandbox.profiles.agy.work = {
        default = true;
        externallySandboxed = true;
      };
    };

    "an externally sandboxed profile when allowUnsandboxed is false" = withAllAgents {
      programs.agent-sandbox = {
        allowUnsandboxed = false;

        profiles.claude.work = {
          default = true;
          externallySandboxed = true;
        };
      };
    };

    "instructions on a profile that agent-sandbox contains" = withAllAgents {
      programs.agent-sandbox.profiles.claude.work = {
        default = true;
        instructions = "Do not run nix.";
      };
    };

    "instructions for an agent without systemPromptFlag" = withAllAgents {
      programs.agent-sandbox.profiles.codex.work = {
        default = true;
        externallySandboxed = true;
        instructions = "Do not run nix.";
      };
    };

    "session instructions with a key that is not a key" = withAllAgents {
      programs.agent-sandbox.agents.codex.sessionInstructions.configKey.key = "developer instructions";
    };

    "session instructions in a file outside the directory" = withAllAgents {
      programs.agent-sandbox.agents.agy.sessionInstructions.addDir.file = "../AGENTS.md";
    };

    "a summarizer that is not an agent or a profile" = withAllAgents {
      programs.agent-sandbox.summarize.order = [ { agent = "not-an-agent"; } ];
    };

    "a summarizer without summarizeArgs" = withAllAgents {
      programs.agent-sandbox.summarize.order = [ { agent = "codex"; } ];
    };

    "a summarizer with a profile that does not exist" = withAllAgents {
      programs.agent-sandbox.summarize.order = [
        {
          agent = "claude";
          profile = "work";
        }
      ];
    };

    "a summarizer with a mode that does not exist" = withAllAgents {
      programs.agent-sandbox.summarize.order = [
        {
          agent = "claude";
          mode = "not-a-mode";
        }
      ];
    };

    "a summarizer with a mode on an externally sandboxed profile" = withAllAgents {
      programs.agent-sandbox = {
        profiles.claude = {
          personal.default = true;
          work.externallySandboxed = true;
        };

        summarize.order = [
          {
            agent = "claude";
            profile = "work";
            mode = "sandbox+open";
          }
        ];
      };
    };

    "a worker that is not an agent or a profile" = withAllAgents {
      programs.agent-sandbox.workers.helper.agent = "not-an-agent";
    };

    "a worker without workerArgs" = withAllAgents {
      programs.agent-sandbox.workers.helper.agent = "codex";
    };

    "a worker with a name that is not lowercase" = withAllAgents {
      programs.agent-sandbox.workers.Helper.agent = "claude";
    };

    "a worker with a mode that does not exist" = withAllAgents {
      programs.agent-sandbox.workers.helper = {
        agent = "claude";
        mode = "not-a-mode";
      };
    };

    "a worker in the home mode" = withAllAgents {
      programs.agent-sandbox.workers.helper = {
        agent = "claude";
        mode = "home";
      };
    };

    "a worker with a mode on an externally sandboxed profile" = withAllAgents {
      programs.agent-sandbox = {
        profiles.claude = {
          personal.default = true;
          work.externallySandboxed = true;
        };

        workers.helper = {
          agent = "claude";
          profile = "work";
          mode = "sandbox+nix";
        };
      };
    };

    "a worker with a setting that its agent has no flag for" = withAllAgents {
      programs.agent-sandbox.workers.helper = {
        agent = "agy";
        effort = "high";
      };
    };

    "a worker that bypasses the permissions" = withAllAgents {
      programs.agent-sandbox.workers.helper = {
        agent = "claude";
        permissionMode = "bypassPermissions";
      };
    };

    "a worker with a comma in a tool" = withAllAgents {
      programs.agent-sandbox.workers.helper = {
        agent = "claude";
        allowedTools = [ "Read,Write" ];
      };
    };

    "a git repository that is not <host>/<path>" = withAllAgents {
      programs.agent-sandbox.gitReadOnlyRepos."example.com/owner/../repo.git" = { };
    };

    "a git repository's key that the home mode shows" = withAllAgents {
      programs.agent-sandbox.gitReadOnlyRepos."example.com/owner/repo.git".identityFile = "~/keys/repo";
    };

    "a summarizer two times" = withAllAgents {
      programs.agent-sandbox.summarize.order = [
        { agent = "claude"; }
        { agent = "claude"; }
      ];
    };
  };

  # The settings of the default modes, without the package.
  defaults =
    (lib.evalModules {
      modules = [
        ../nix/module
        { _module.args.pkgs = pkgs; }
      ]
      ++ withAllAgents { };
    }).config.programs.agent-sandbox;

  # The flags of the default modes, as `<mode>: --<flag> <status>`.
  expectedFlags = [
    "home: --nix refused"
    "home: --offline has"
    "home: --open refused"
    "home: --read-only has"
    "home: --system has"
    "sandbox: --nix takes"
    "sandbox: --offline takes"
    "sandbox: --open takes"
    "sandbox: --read-only takes"
    "sandbox: --system takes"
  ];

  flagStates = lib.concatLists (
    lib.mapAttrsToList (
      mode: f:
      map (
        x:
        "${mode}: --${x.name} ${
          if x.status == "Has" then
            "has"
          else if x.status == "Takes" then
            "takes"
          else
            "refused"
        }"
      ) f.json.flags
    ) defaults.modeFlags.modes
  );

  # The pairs of flags that the default modes refuse, as `<mode>: --<a> --<b>`.
  expectedPairs = [
    "sandbox: --nix --offline"
    "sandbox: --offline --open"
  ];

  refusedPairs = lib.concatLists (
    lib.mapAttrsToList (
      mode: f: map (p: "${mode}: ${lib.concatMapStringsSep " " (x: "--${x}") p.flags}") f.json.pairs
    ) defaults.modeFlags.modes
  );

  # The settings (`programs.agent-sandbox`) of the module with `modules` and the
  # flake's packages.
  configOf =
    modules:
    (lib.evalModules {
      modules = [
        ../nix/module
        { _module.args.pkgs = pkgs; }
        {
          programs.agent-sandbox = {
            programPackage = self.packages.${system}.agent-sandbox;
            nonoPackage = self.packages.${system}.nono;
          };
        }
      ]
      ++ modules;
    }).config.programs.agent-sandbox;

  # Each flag and pair of flags of each mode whose merged parts are not the settings of
  # the mode with them (`partsMismatches` in nix/module/sandbox.nix), with the default
  # settings and with the team's.
  mismatches = (configOf (withAllAgents { })).partsMismatches ++ (configOf [ team ]).partsMismatches;

  # nono's `allow_domain` of a session with the team's settings.
  teamAllowDomain =
    ((configOf [ team ]).nonoProfile {
      domains = { };
      openNetwork = false;
    }).network.allow_domain;

  isEntryOf = domain: entry: lib.isAttrs entry && entry.domain == domain;

  # repo1.maven.org (the preset `mill`) is a plain host without request rules, and
  # gitlab.example.com keeps its request rules.
  tunnelRendered =
    lib.elem "repo1.maven.org" teamAllowDomain
    && !lib.any (isEntryOf "repo1.maven.org") teamAllowDomain
    && lib.any (isEntryOf "gitlab.example.com") teamAllowDomain;

  # Those of `wrong` that evaluate: none must.
  accepted = lib.filterAttrs (
    _: modules:
    (builtins.tryEval
      (mkAgentSandbox {
        inherit pkgs modules;
      }).drvPath
    ).success
  ) wrong;
in
{
  standalone = self.packages.${system}.default;

  team = mkAgentSandbox {
    inherit pkgs;
    modules = [ team ];
  };

  profiles = mkAgentSandbox {
    inherit pkgs;
    modules = withAllAgents {
      programs.agent-sandbox.profiles.claude = {
        personal.default = true;
        work.externallySandboxed = true;
      };

      # A profile without the sandbox, and the default profile in a mode.
      programs.agent-sandbox.summarize.order = [
        {
          agent = "claude";
          profile = "work";
        }

        {
          agent = "claude";
          mode = "sandbox+open";
        }
      ];

      # A worker without the sandbox, and a worker in a mode of the sandbox.
      programs.agent-sandbox.workers = {
        claude-work = {
          agent = "claude";
          profile = "work";
          permissionMode = "acceptEdits";
          allowedTools = [ "mcp__metals__*" ];
          maxTurns = 40;
        };

        claude-nix = {
          agent = "claude";
          mode = "sandbox+nix";
          effort = "high";
        };
      };
    };
  };

  home-manager =
    (home-manager.lib.homeManagerConfiguration {
      inherit pkgs;

      modules = [
        self.homeManagerModules.default
        team
        {
          home.username = "check";
          home.homeDirectory = if isLinux then "/home/check" else "/Users/check";
          home.stateVersion = "26.05";
          programs.agent-sandbox.enable = true;
        }
      ];
    }).activationPackage;

  mode-flags =
    lib.throwIf (flagStates != expectedFlags)
      "The flags of the default modes are ${lib.concatStringsSep ", " flagStates}, not ${lib.concatStringsSep ", " expectedFlags}."
      (
        lib.throwIf (refusedPairs != expectedPairs)
          "The default modes refuse the pairs of flags ${lib.concatStringsSep ", " refusedPairs}, not ${lib.concatStringsSep ", " expectedPairs}."
          (
            lib.throwIf (mismatches != [ ])
              "The merged parts of these variants are not their settings: ${lib.concatStringsSep ", " mismatches}."
              (pkgs.runCommand "mode-flags" { } "touch $out")
          )
      );

  git-ssh = import ./git-ssh.nix {
    inherit pkgs;
    configOf = module: configOf (withAllAgents module);
  };

  tunnels =
    lib.throwIfNot tunnelRendered
      "nono's allow_domain with the team's settings does not have repo1.maven.org as a tunnel and gitlab.example.com with its rules: ${builtins.toJSON teamAllowDomain}."
      (pkgs.runCommand "tunnels" { } "touch $out");

  wrong-settings-fail =
    lib.throwIf (accepted != { })
      "These wrong settings evaluate, but must fail: ${lib.concatStringsSep ", " (lib.attrNames accepted)}."
      (pkgs.runCommand "wrong-settings-fail" { } "touch $out");
}
// lib.optionalAttrs isLinux {
  vm = import ./vm.nix {
    inherit pkgs mkAgentSandbox;
    inherit (self.lib) allAgents;
  };

  nono-fallback = import ./nono-fallback.nix {
    inherit pkgs;
    inherit (self.packages.${system}) nono;
  };

  mcp-bridge = import ./mcp-bridge.nix {
    inherit pkgs mkAgentSandbox;
    inherit (self.lib) allAgents;
  };
}
