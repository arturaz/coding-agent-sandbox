# Multiple login profiles per agent (`programs.agent-sandbox.profiles`). Each profile
# gets its own sandbox home, project state, watched state and update stamp under
# `profilesDir`, and its own config directory outside the sandbox (`unsandboxedConfigEnv`).
# One profile per agent has `default = true`: `<agent>`, `<agent>-mode`,
# `<agent>-move-settings` and `claudeVscodeWrapper` use it. A profile with
# `externallySandboxed = true` skips agent-sandbox and runs the agent from its
# unsandboxed install because an outside sandbox already contains it. Without profiles
# for an agent, it uses `programs.agent-sandbox.home` and `projectStore` as before. See
# docs/agent-sandbox.md.
{
  config,
  lib,
  ...
}:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox;
  homePaths = import ./home-paths.nix { inherit lib; };

  # A profile name that a person types (`<agent>-<profile>`).
  namePattern = "[a-z][a-z0-9-]*";
  isName = name: builtins.match namePattern name != null;

  # Suffixes that sandbox.nix uses for other commands of an agent.
  reservedNames = [
    "mode"
    "move-settings"
    "unsandboxed"
    "install"
    "vscode"
    "open-url"
    "approve"
    "dir-approve"
    "host-command"
  ];

  profileSubmodule = types.submodule {
    options = {
      default = lib.mkEnableOption ''
        the default profile for this agent (`<agent>`, `<agent>-mode`,
        `<agent>-move-settings`)
      '';

      externallySandboxed = lib.mkEnableOption ''
        running this profile without agent-sandbox because a sandbox outside
        agent-sandbox (for example, the organization's managed settings of the
        agent) already contains it. The profile's commands then start the agent
        from its unsandboxed install
      '';

      instructions = lib.mkOption {
        type = types.lines;
        default = "";

        description = ''
          Text that the agent adds to its system prompt each time this profile
          starts (the agent's `systemPromptFlag`), for example the rules of the
          outside sandbox. A worker of the profile gets it too. Only with
          `externallySandboxed`. Empty: none.
        '';
      };
    };
  };

  instanceSubmodule = types.submodule {
    options = {
      agent = lib.mkOption {
        type = types.str;
        description = "The agent's name in `programs.agent-sandbox.agents`.";
      };

      profile = lib.mkOption {
        type = types.nullOr types.str;
        description = "The profile's name, or null when the agent has no profiles.";
      };

      sandboxHome = lib.mkOption {
        type = homePaths.type;
        description = "The sandbox home directory of this instance.";
      };

      projectStore = lib.mkOption {
        type = homePaths.type;
        description = "Linux: the directory with each project's state for this instance.";
      };

      unsandboxedEnv = lib.mkOption {
        type = types.attrsOf homePaths.type;
        description = "Environment variables for `<name>-mode unsandboxed`.";
      };

      isDefault = lib.mkOption {
        type = types.bool;
        description = "Whether the plain `<agent>` commands use this instance.";
      };

      externallySandboxed = lib.mkOption {
        type = types.bool;
        description = "Whether an outside sandbox contains this instance, so its commands skip agent-sandbox.";
      };

      instructions = lib.mkOption {
        type = types.str;
        description = "The text for the agent's system prompt (the profile's `instructions`). Empty: none.";
      };
    };
  };

  # Environment variables for an agent's profile in unsandboxed mode.
  unsandboxedEnvFor =
    agent: profile:
    let
      env = cfg.agents.${agent}.unsandboxedConfigEnv or null;
    in
    lib.optionalAttrs (env != null) {
      ${env.var} = "~/${env.dirPrefix}-${profile}";
    };

  # Concrete instances for one active agent.
  instancesOf =
    agent:
    let
      agentProfiles = cfg.profiles.${agent} or { };
    in
    if agentProfiles == { } then
      {
        ${agent} = {
          inherit agent;
          profile = null;
          sandboxHome = cfg.home;
          inherit (cfg) projectStore;
          unsandboxedEnv = { };
          isDefault = true;
          externallySandboxed = false;
          instructions = "";
        };
      }
    else
      lib.mapAttrs' (
        profile: prof:
        let
          instanceName = "${agent}-${profile}";
        in
        lib.nameValuePair instanceName {
          inherit agent profile;
          sandboxHome = "${cfg.profilesDir}/${instanceName}/home";
          projectStore = "${cfg.profilesDir}/${instanceName}/projects";
          unsandboxedEnv = unsandboxedEnvFor agent profile;
          isDefault = prof.default;
          inherit (prof) externallySandboxed instructions;
        }
      ) agentProfiles;

  # Unsandboxed credentials files of all configured profiles, hidden in the home mode.
  profileCredentials = lib.concatLists (
    lib.mapAttrsToList (
      agent: agentProfiles:
      let
        env = cfg.agents.${agent}.unsandboxedConfigEnv or null;
      in
      lib.optionals (env != null && env.credentials != null) (
        map (profile: "${env.dirPrefix}-${profile}/${env.credentials}") (lib.attrNames agentProfiles)
      )
    ) cfg.profiles
  );

  profileErrors =
    agent: agentProfiles:
    let
      at = "programs.agent-sandbox.profiles.${agent}";
      defaults = lib.attrNames (lib.filterAttrs (_: p: p.default) agentProfiles);
      knownAgent = cfg.agents ? ${agent};
    in
    lib.optional (
      !knownAgent
    ) "${at}: ${agent} is not a known agent (${lib.concatStringsSep ", " (lib.attrNames cfg.agents)})."
    ++ lib.concatLists (
      lib.mapAttrsToList (
        profile: prof:
        lib.optional (!isName profile) "${at}.${profile}: the name of a profile must match ${namePattern}."
        ++ lib.optional (lib.elem profile reservedNames) "${at}.${profile}: ${profile} is a reserved command name."
        ++ lib.optional (
          cfg.agents ? "${agent}-${profile}"
        ) "${at}.${profile}: ${agent}-${profile} is the name of an agent."
        ++
          lib.optional (prof.externallySandboxed && knownAgent && cfg.agents.${agent}.unsandboxed == null)
            "${at}.${profile}.externallySandboxed: ${agent} has no unsandboxed program (programs.agent-sandbox.agents.${agent}.unsandboxed is null)."
        ++
          lib.optional (prof.externallySandboxed && !cfg.allowUnsandboxed)
            "${at}.${profile}.externallySandboxed: set programs.agent-sandbox.allowUnsandboxed = true to use externallySandboxed."
        # agent-sandbox's own commands (agent-mode) do not give the text to the agent.
        ++
          lib.optional (prof.instructions != "" && !prof.externallySandboxed)
            "${at}.${profile}.instructions: only a profile with externallySandboxed = true can have instructions."
        ++
          lib.optional (prof.instructions != "" && knownAgent && cfg.agents.${agent}.systemPromptFlag == null)
            "${at}.${profile}.instructions: ${agent} has no flag for its system prompt (programs.agent-sandbox.agents.${agent}.systemPromptFlag is null)."
      ) agentProfiles
    )
    ++ lib.optionals (agentProfiles != { } && lib.length defaults != 1) [
      (
        if defaults == [ ] then
          "${at}: set default = true on one profile."
        else
          "${at}: set default = true on only one profile, not ${lib.concatStringsSep ", " defaults}."
      )
    ];

  overlaps = a: b: lib.hasPrefix "${a}/" "${b}/" || lib.hasPrefix "${b}/" "${a}/";
in
{
  options.programs.agent-sandbox = {
    profilesDir = lib.mkOption {
      type = homePaths.type;
      internal = true;
      readOnly = true;
      default = "~/.local/share/agent-sandbox/profiles";

      description = ''
        The directory that holds each profile's sandbox home and project state
        (`<agent>-<profile>/home` and `<agent>-<profile>/projects`).
      '';
    };

    profiles = lib.mkOption {
      type = types.attrsOf (types.attrsOf profileSubmodule);
      default = { };

      example = {
        claude = {
          personal.default = true;
          work = { };
        };
      };

      description = ''
        Named login profiles for each agent (`<agent>.<profile>`). Each profile gets
        its own sandbox home, project state, watched state, commands (`<agent>-<profile>`,
        `<agent>-<profile>-mode`, `<agent>-<profile>-move-settings`) and unsandboxed
        config directory. Set `default = true` on one profile per agent: the plain
        `<agent>` commands use that profile.
      '';
    };

    agentInstances = lib.mkOption {
      type = types.attrsOf instanceSubmodule;
      internal = true;
      readOnly = true;
      description = "The concrete agent instances (unprofiled agents and configured profiles).";
      default = lib.mergeAttrsList (map instancesOf (lib.attrNames cfg.activeAgents));
    };

    profileHomes = lib.mkOption {
      type = types.listOf homePaths.type;
      internal = true;
      readOnly = true;
      description = "All sandbox home directories that activation creates with mode 0700.";
      default = lib.unique ([ cfg.home ] ++ map (i: i.sandboxHome) (lib.attrValues cfg.agentInstances));
    };
  };

  config.programs.agent-sandbox = {
    homeHidden = profileCredentials;

    assertions = [
      {
        assertion = !(overlaps cfg.home cfg.profilesDir);
        message = "programs.agent-sandbox.home and profilesDir must not be in each other.";
      }

      {
        assertion = !(overlaps cfg.projectStore cfg.profilesDir);
        message = "programs.agent-sandbox.projectStore and profilesDir must not be in each other.";
      }

      {
        assertion = !(overlaps cfg.unsandboxedPrefix cfg.profilesDir);
        message = "programs.agent-sandbox.unsandboxedPrefix and profilesDir must not be in each other.";
      }
    ]
    ++ map (path: {
      assertion = !(lib.hasPrefix "${path}/" "${cfg.profilesDir}/");
      message = "programs.agent-sandbox.homeHidden: ${path} hides the profiles directory ${cfg.profilesDir}.";
    }) (map (p: "~/${p}") cfg.homeHidden ++ [ cfg.stateDir ])
    ++ map (message: {
      assertion = false;
      inherit message;
    }) (lib.concatLists (lib.mapAttrsToList profileErrors cfg.profiles));
  };
}
