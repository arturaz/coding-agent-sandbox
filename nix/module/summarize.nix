# `agent-summarize <prompt>`: gives the text on its input and the prompt to the agents
# of `programs.agent-sandbox.summarize.order`, one after the other, and prints the first
# answer. An agent that fails, answers nothing or takes too long gives the turn to the
# next. With `--agent`, `--profile` and `--mode`, it asks only that agent. Each entry
# names an agent, a profile and a mode. Without a mode, the agent starts with its main
# command (`<agent>` or `<agent>-<profile>`): in its sandbox, or outside it when an
# outside sandbox contains its profile. Such a profile has no modes. With a mode, it
# starts as `<agent>-mode <mode>` does. It gets `agents.<name>.summarizeArgs` (no tools), and the prompt and the text as
# `summarizeProtocol` says. It starts in an empty directory of its own, thus it reads no
# project's instructions. See docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox;
  homePaths = import ./home-paths.nix { inherit lib; };

  scriptsCommand = import ../lib/scripts-command.nix {
    inherit pkgs lib;
    package = cfg.programPackage;
  };

  # The instances whose agent can answer one prompt and stop.
  canSummarize = lib.filterAttrs (
    _: i: cfg.agents.${i.agent}.summarizeArgs != null
  ) cfg.agentInstances;

  # An entry of `order`: an agent, one of its profiles, and one of the modes.
  entry = types.submodule {
    options = {
      agent = lib.mkOption {
        type = types.str;
        description = "The agent's name in `programs.agent-sandbox.agents`.";
      };

      profile = lib.mkOption {
        type = types.nullOr types.str;
        default = null;

        description = ''
          The profile's name in `programs.agent-sandbox.profiles.<agent>`. Null: the
          default profile, or the agent itself when it has no profiles.
        '';
      };

      mode = lib.mkOption {
        type = types.nullOr types.str;
        default = null;

        description = ''
          The mode's name in `programs.agent-sandbox.modes`, or the name of a variant
          of it with flags (`sandbox+open`, `modeFlags` in modes.nix). Null: the main
          command of the agent or of the profile (the mode `sandbox`, or no
          agent-sandbox on a profile with `externallySandboxed`). A profile with
          `externallySandboxed` has no modes, thus its mode is null.
        '';
      };
    };
  };

  # The name of the instance that `e` names, or null when there is none.
  instanceOf =
    e:
    let
      matches = lib.filterAttrs (
        _: i: i.agent == e.agent && (if e.profile == null then i.isDefault else i.profile == e.profile)
      ) cfg.agentInstances;
    in
    if matches == { } then null else lib.head (lib.attrNames matches);

  at = "programs.agent-sandbox.summarize.order";

  errorsOf =
    e:
    let
      name = instanceOf e;
      what = "${e.agent}${lib.optionalString (e.profile != null) " (profile ${e.profile})"}";
    in
    if !(cfg.activeAgents ? ${e.agent}) then
      [
        "${at}: ${e.agent} is not an agent of programs.agent-sandbox.enabledAgents (${lib.concatStringsSep ", " (lib.attrNames cfg.activeAgents)})."
      ]
    else if name == null then
      [ "${at}: ${what}: programs.agent-sandbox.profiles.${e.agent} has no such profile." ]
    else
      lib.optional (!(canSummarize ? ${name}))
        "${at}: ${what} cannot summarize (programs.agent-sandbox.agents.${e.agent}.summarizeArgs is null)."
      ++ lib.optional (
        e.mode != null && cfg.modeFlags.variantError e.mode != null
      ) "${at}: ${what}: ${e.mode}: ${cfg.modeFlags.variantError e.mode}"
      ++
        lib.optional (e.mode != null && cfg.agentInstances.${name}.externallySandboxed)
          "${at}: ${what}: an outside sandbox contains it (externallySandboxed), thus it has no modes. Remove the mode.";

  command = scriptsCommand {
    name = "agent-summarize";

    settings = {
      inherit (cfg.summarize) directory;
      timeout = cfg.summarize.timeoutSeconds;

      # All that `--agent`, `--profile` and `--mode` can choose.
      instances = lib.mapAttrsToList (name: i: {
        command = name;
        inherit (i) agent profile isDefault;
        args = cfg.agents.${i.agent}.summarizeArgs;

        # The names of the cases of `Protocol` (AgentSummarize.scala).
        protocol =
          {
            print = "Print";
            agyStreamJson = "AgyStreamJson";
          }
          .${cfg.agents.${i.agent}.summarizeProtocol};

        main = lib.getExe cfg.instanceCommands.${name};

        modes = lib.mapAttrsToList (mode: c: {
          name = mode;
          program = lib.getExe c;
          flags = cfg.modeFlags.modes.${mode}.json;
        }) cfg.instanceModeCommands.${name};
      }) canSummarize;

      order = map (e: { inherit (e) agent profile mode; }) cfg.summarize.order;
    };
  };
in
{
  options.programs.agent-sandbox.summarize = {
    order = lib.mkOption {
      type = types.listOf entry;
      default = lib.mapAttrsToList (_: i: { inherit (i) agent profile; }) canSummarize;
      defaultText = lib.literalMD "each agent and profile with `summarizeArgs`, by name, in its main command";

      example = [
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

      description = ''
        The agents, profiles and modes that `agent-summarize` asks, in this order. It
        asks the next one when one fails. Empty: there is no `agent-summarize`.
      '';
    };

    timeoutSeconds = lib.mkOption {
      type = types.ints.positive;

      # The first start of an agent's sandbox can install the agent.
      default = 120;
      description = "How long `agent-summarize` waits for the answer of one agent.";
    };

    directory = lib.mkOption {
      type = homePaths.type;
      internal = true;
      readOnly = true;
      default = "~/.local/share/agent-sandbox/summarize";

      description = ''
        The empty directory that the agents start in. It is always the same: in a new
        directory each time, the sandbox would keep the state of a new project each
        time.
      '';
    };

    command = lib.mkOption {
      type = types.nullOr types.package;
      internal = true;
      readOnly = true;
      description = "`agent-summarize`, or null when `order` is empty.";
      default = if cfg.summarize.order == [ ] then null else command;
    };
  };

  config.programs.agent-sandbox.assertions = [
    {
      assertion = lib.allUnique cfg.summarize.order;
      message = "${at}: an entry is in the list more than one time.";
    }
  ]
  ++ map (message: {
    assertion = false;
    inherit message;
  }) (lib.concatMap errorsOf (lib.unique cfg.summarize.order));
}
