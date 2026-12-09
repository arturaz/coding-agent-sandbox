# The workers of a boss agent (`programs.agent-sandbox.workers`). A session that starts
# with `<agent>-mode --worker <name>` (the boss) gets `agent-worker` in its sandbox. It
# gives a prompt to the worker, waits for its end, and shows its answer and its session.
# The boss then examines the changes, runs the checks in its own sandbox, and continues
# the worker's session with `--session <id>`. The worker runs outside the boss's sandbox
# (agent-worker-host, sandbox.nix): with its own command, in the project, with the
# arguments of this file. The boss gives only the prompt, a session, and the options of
# `agent-worker` that this file allows. Each worker names an agent, a profile and a mode
# (instance-entry.nix): for example a profile that an outside sandbox contains
# (`externallySandboxed`). See docs/agent-sandbox.md.
{ config, lib, ... }:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox;
  entries = import ./instance-entry.nix { inherit lib cfg; };

  worker = types.submodule {
    options = entries.options // {
      model = lib.mkOption {
        type = types.nullOr (types.strMatching "[A-Za-z0-9][]A-Za-z0-9._:[-]{0,99}");
        default = null;
        example = "opus";

        description = ''
          The worker's model (Claude Code's `--model`). Null: the agent's own model.
          `agent-worker --model` replaces it for one run.
        '';
      };

      effort = lib.mkOption {
        type = types.nullOr (
          types.enum [
            "low"
            "medium"
            "high"
            "max"
          ]
        );

        default = null;

        description = ''
          How long the worker thinks (Claude Code's `--effort`). Null: the agent's own
          effort. `agent-worker --effort` replaces it for one run.
        '';
      };

      # Not `bypassPermissions`: the worker runs outside the boss's sandbox, and the
      # boss's prompt (with a prompt injection in it) would then run any command
      # without a rule of the worker.
      permissionMode = lib.mkOption {
        type = types.nullOr (
          types.enum [
            "default"
            "acceptEdits"
            "plan"
            "dontAsk"
            "auto"
          ]
        );

        default = null;
        example = "acceptEdits";

        description = ''
          The worker's permission mode (Claude Code's `--permission-mode`). The worker
          cannot ask a person: it denies what it must ask for. Thus a worker that
          changes files needs `acceptEdits`. Null: the agent's own mode.
        '';
      };

      allowedTools = lib.mkOption {
        type = types.listOf (types.strMatching "[^,-][^,]*");
        default = [ ];
        example = [ "mcp__metals__*" ];

        description = ''
          The tools that the worker uses without a question (Claude Code's
          `--allowedTools`): for example the tools of its MCP servers. Give only the
          tools that the worker needs.
        '';
      };

      maxTurns = lib.mkOption {
        type = types.nullOr (types.ints.between 1 1000);
        default = null;

        description = ''
          The limit of turns of each run (Claude Code's `--max-turns`).
          `agent-worker --max-turns` can give a lower one. Null: no limit.
        '';
      };

      timeoutSeconds = lib.mkOption {
        type = types.ints.between 10 86400;

        # Long enough for a task of some files with builds in it.
        default = 1800;
        description = "How long a run can take. Then agent-worker-host stops the worker.";
      };

      maxRunsPerSession = lib.mkOption {
        type = types.ints.between 1 1000;

        # Enough for a task and its corrections. A loop of the boss stops there.
        default = 20;
        description = "How many runs a session of the boss can start.";
      };

      promptPreamble = lib.mkOption {
        type = types.lines;
        default = "";

        description = ''
          The text before the boss's prompt in a run that starts a new session: the
          rules of the worker's environment, for example the commands that it cannot
          run. Empty: none.
        '';
      };
    };
  };

  # The instances whose agent can be a worker.
  canWork = name: cfg.agents.${cfg.agentInstances.${name}.agent}.workerArgs != null;

  # What is wrong with the worker `name`, as messages.
  errorsOf =
    name: w:
    let
      at = "programs.agent-sandbox.workers.${name}";
      instance = entries.instanceOf w;
      agentFlags = cfg.agents.${w.agent}.workerFlags or { };

      # A setting of the worker that the agent has no flag for.
      noFlag =
        option: set:
        lib.optional (set && agentFlags.${option} or null == null)
          "${at}.${option}: the agent ${w.agent} has no flag for it (programs.agent-sandbox.agents.${w.agent}.workerFlags.${option} is null).";

      entryErrors = entries.errorsOf {
        inherit at;
        can = canWork;
        cannot = e: "cannot be a worker (programs.agent-sandbox.agents.${e.agent}.workerArgs is null).";
      } w;
    in
    lib.optional (
      builtins.match "[a-z0-9][a-z0-9-]{0,62}" name == null
    ) "${at}: the name must be lowercase letters, digits and -, and start with a letter or a digit."
    ++ entryErrors
    ++ lib.optionals (entryErrors == [ ] && instance != null) (
      lib.optional (
        w.mode == null && !(cfg.instanceCommands ? ${instance})
      ) "${at}: ${instance} has no command (programs.agent-sandbox.allowUnsandboxed is false)."
      ++ lib.optional (
        w.mode != null && cfg.modes.${entries.baseMode w}.files == "home"
      ) "${at}: the mode ${w.mode} reads your home. A worker works in the project of its boss."
      ++ noFlag "model" (w.model != null)
      ++ noFlag "effort" (w.effort != null)
      ++ noFlag "maxTurns" (w.maxTurns != null)
      ++ noFlag "permissionMode" (w.permissionMode != null)
      ++ noFlag "allowedTools" (w.allowedTools != [ ])
    );
in
{
  options.programs.agent-sandbox.workers = lib.mkOption {
    type = types.attrsOf worker;
    default = { };

    example = {
      claude-work = {
        agent = "claude";
        profile = "work";
        permissionMode = "acceptEdits";
        maxTurns = 40;
      };
    };

    description = ''
      The workers that a boss agent can run (`<agent>-mode --worker <name>`), by name.
      Each names an agent, a profile and a mode, and the settings of its runs. A boss
      runs its worker with `agent-worker` in its sandbox, without a question for each
      run. The worker runs outside the boss's sandbox, in the project: give a worker
      only an agent, a profile or a mode whose access you accept for any prompt of the
      boss.
    '';
  };

  config.programs.agent-sandbox.assertions = map (message: {
    assertion = false;
    inherit message;
  }) (lib.concatLists (lib.mapAttrsToList errorsOf cfg.workers));
}
