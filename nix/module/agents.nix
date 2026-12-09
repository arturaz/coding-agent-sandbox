# The coding agents (`programs.agent-sandbox.agents`), each from its vendor (nix/lib/self-updating.nix).
{
  config,
  lib,
  pkgs,
  ...
}:
let
  agents = import ../lib/self-updating.nix { inherit pkgs; };

  # The commands of the agents without the sandbox, with their own install.
  unsandboxed = {
    inherit (pkgs) nodejs;
    prefix = homePaths.inDoubleQuotes config.programs.agent-sandbox.unsandboxedPrefix;
  };
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };
  homePaths = import ./home-paths.nix { inherit lib; };

  # The status line of Claude Code and agy: the sandbox mode and the profile of the
  # session (inside/status-line.sh). The agents read it from `--settings`, which comes
  # before the user's settings. Thus it shows in all modes, also without the sandbox.
  statusLine = pkgs.writeShellApplication {
    name = "agent-status-line";
    runtimeInputs = [ pkgs.jq ];
    text = builtins.readFile ./inside/status-line.sh;
  };

  settingsArgs = name: settings: [
    "--settings"
    (pkgs.writeText name (builtins.toJSON settings))
  ];

  # Claude Code's flag that adds a text to its system prompt.
  appendSystemPrompt = "--append-system-prompt";

  claudeArgs = settingsArgs "claude-settings.json" {
    statusLine = {
      type = "command";
      command = lib.getExe statusLine;
    };
  };
in
{
  programs.agent-sandbox.agents = {
    claude = {
      # The agents' sandbox updates it (`install`): the agent cannot change its install.
      program = agents.claude {
        inherit (pkgs) nodejs;
        env.DISABLE_AUTOUPDATER = "1";
        args = claudeArgs;
      };
      unsandboxed = agents.claude (unsandboxed // { args = claudeArgs; });

      # The small model: the summaries are short. No tools, no MCP servers, and no saved
      # session.
      summarizeArgs = [
        "-p"
        "--model"
        "haiku"
        "--tools"
        ""
        "--strict-mcp-config"
        "--no-session-persistence"
      ];

      # A worker does one prompt with its tools, and writes its events as JSON lines.
      # The prompt comes on the input: `--allowedTools` takes all the words after it.
      workerArgs = [
        "-p"
        "--output-format"
        "stream-json"
        "--verbose"
      ];

      workerFlags = {
        model = "--model";
        effort = "--effort";
        maxTurns = "--max-turns";
        permissionMode = "--permission-mode";
        allowedTools = "--allowedTools";
      };

      # Also in print mode, thus a worker of the profile gets the instructions too.
      systemPromptFlag = appendSystemPrompt;

      # The same flag as `systemPromptFlag`.
      sessionInstructions.flag = appendSystemPrompt;

      unsandboxedConfigEnv = {
        var = "CLAUDE_CONFIG_DIR";
        dirPrefix = ".claude";
        credentials = ".credentials.json";
      };

      # The IDE extension (VS Code's) writes a lock file there for each window, with
      # its port and the token that the connection needs. Claude Code reads it for
      # /ide. Read-only, because Claude Code deletes a lock file when the process of
      # its IDE (`pid` in the file) does not exist. In the sandbox's PID namespace, no
      # process of the user exists, so it would delete all of them.
      readOnly = [ "~/.claude/ide" ];

      # VS Code's terminal sets it to the port of the window's server for /ide. Only
      # the extension's tools are on that port: diffs that the user accepts, tabs, the
      # diagnostics and the selected text. Its tool `executeCode` runs Python in a
      # Jupyter kernel outside the sandbox, but only through the Jupyter extension
      # (install it only with a reason), and only after the user accepts the code
      # in VS Code.
      forwardPorts = [ "CLAUDE_CODE_SSE_PORT" ];

      settings = [
        ".claude"
        ".claude.json"
      ];

      resume = {
        flag = "--resume";
        join = "space";
      };

      # The fields of the project's settings that cannot run a command, load code, or
      # let the agent do more without a question. `claude-mode unsandboxed` shows all
      # other fields. This is an allowlist because each release of Claude Code can
      # add a field that runs a command (`fileSuggestion`, `otelHeadersHelper`,
      # `awsAuthRefresh` came this way). Such a field shows, and does not pass
      # silently. Add a field only when you know what it does. Not `env` (NODE_OPTIONS
      # runs code), the plugins and marketplaces (they bring hooks and MCP servers),
      # `sandbox`, `agent` (an agent file can have hooks and MCP servers), and not the
      # fields that delete data (`cleanupPeriodDays`). Not the fields that turn a
      # restriction off with one value, for example `disableAllHooks`: the project's
      # value replaces the user's. Claude Code puts settings.local.json into
      # .gitignore, thus the diff does not show it.
      safeProjectSettings =
        let
          settings = {
            # The model, its reasoning, and the size of its context.
            model = true;
            fallbackModel = true;
            advisorModel = true;
            effortLevel = true;
            maxEffortLevel = true;
            modelSettings = true;
            alwaysThinkingEnabled = true;
            showThinkingSummaries = true;
            autoCompactEnabled = true;
            autoCompactWindow = true;
            precomputeCompactionEnabled = true;
            idleCompaction = true;
            promptCacheTtl = true;
            subagentPromptCacheTtl = true;
            skillListingMaxDescChars = true;
            skillListingBudgetFraction = true;
            bashOutputMaxChars = true;
            includeGitInstructions = true;

            # The look of the terminal and of the replies.
            "$schema" = true;
            theme = true;
            outputStyle = true;
            language = true;
            viewMode = true;
            defaultView = true;
            tui = true;
            editorMode = true;
            verbose = true;
            spinnerTipsEnabled = true;
            spinnerVerbs = true;
            companyAnnouncements = true;
            syntaxHighlightingDisabled = true;
            maxProseWidth = true;
            prefersReducedMotion = true;
            timeFormat = true;
            timeZone = true;
            showTurnDuration = true;
            showMessageTimestamps = true;
            terminalProgressBarEnabled = true;
            terminalTitleFromRename = true;
            autoScrollEnabled = true;
            wheelScrollAccelerationEnabled = true;
            emojiCompletionEnabled = true;
            promptSuggestionEnabled = true;
            todoFeatureEnabled = true;
            showClearContextOnPlanAccept = true;
            bashEditDiffEnabled = true;
            respondToBashCommands = true;
            preferredNotifChannel = true;
            respectGitignore = true;
            fileCheckpointingEnabled = true;
            includeCoAuthoredBy = true;

            # A project can only turn Artifacts off with these.
            enableArtifact = true;
            disableArtifact = true;

            # Restrictions that the project cannot lift: the only value of
            # `disableAutoMode` is "disable", and `true` in any file wins for the
            # `block...` fields. The rules of `deny` and `ask` join the user's.
            # `allow`, `defaultMode` and `additionalDirectories` let the agent do more
            # without a question, thus they show.
            disableAutoMode = true;

            permissions = {
              deny = true;
              ask = true;
              disableAutoMode = true;
              disableBypassPermissionsMode = true;
              blockReadsOutsideWorkingDirectories = true;
              blockWritesOutsideWorkingDirectories = true;
            };
          };
        in
        {
          ".claude/settings.json" = settings;
          ".claude/settings.local.json" = settings;

          # Each field starts commands: the MCP servers.
          ".mcp.json" = { };
        };

      # The MCP servers of the user and of each project start commands in the sessions,
      # the skills, subagents, commands and output styles go into their context, and a
      # marketplace's source is where plugins come from. Plugins start only from the
      # settings, which are fixed.
      watched = {
        json = {
          ".claude.json" = [
            [ "mcpServers" ]
            [
              "projects"
              "*"
              "mcpServers"
            ]
          ];

          ".claude/plugins/known_marketplaces.json" = [
            [
              "*"
              "source"
            ]
          ];
        };

        trees = [
          ".claude/skills"
          ".claude/agents"
          ".claude/commands"
          ".claude/output-styles"
        ];

        # Claude Code downloads the skills of the user's claude.ai organization into
        # this directory, and replaces them when the organization changes them. Thus
        # it changes without an agent, frequently.
        summarized.".claude/skills/synced" =
          "Claude Code downloads the skills of your claude.ai organization into this directory, and replaces them when the organization changes them. Each session of each project reads these skills as instructions, and can run their scripts. An agent in the sandbox can also change these files. If your organization did not change its skills, examine these files.";

        ignore = [
          # Claude Code writes a sync round ID here on each skill sync, even when no
          # skill changed. It does not read this file as a skill or script.
          ".claude/skills/synced/*/.last-complete-round"
        ];

        ignoreJson = {
          # Claude Code updates these timestamps in manifest.json on each skill sync,
          # even when no skill changed. The sandbox still watches all other fields
          # (names, descriptions, and any unknown field).
          ".claude/skills/synced/*/manifest.json" = [
            [ "lastUpdated" ]
            [
              "skills"
              "*"
              "updatedAt"
            ]
          ];
        };
      };

      # The sessions of each project: transcripts and memory (projects/<path name>/, the
      # only one that moves in), the copies of the changed files, the lists, the plans,
      # the shell's state, the pasted text and the logs. Not history.jsonl, the prompts
      # of all projects: Claude Code refuses it when it is not a plain file, and it
      # would see a file that the sandbox mounts as rewritten.
      projectState = {
        ".claude/projects" = "pathName";
        ".claude/file-history" = "nothing";
        ".claude/todos" = "nothing";
        ".claude/plans" = "nothing";
        ".claude/shell-snapshots" = "nothing";
        ".claude/session-env" = "nothing";
        ".claude/paste-cache" = "nothing";
        ".claude/debug" = "nothing";
      };

      # The settings have the hooks, the status line and `apiKeyHelper`: commands that
      # run in each session. CLAUDE.md has the instructions of all projects. Not
      # ~/.claude.json: Claude Code writes it all the time (docs/agent-sandbox.md).
      fixedFiles = {
        ".claude/settings.json" = "{}\n";
        ".claude/CLAUDE.md" = "";
      };

      # Also the connectors, and the domains of each feature that is on
      # (`programs.agent-sandbox.claude`). The definitions merge: the lists of a domain join.
      domains = lib.mkMerge (
        [
          sandboxSettings.agentDomains.claude
          sandboxSettings.sharingDomains.claude
        ]
        ++ lib.mapAttrsToList (
          name: feature: lib.mkIf config.programs.agent-sandbox.claude.${name} feature.domains
        ) sandboxSettings.claudeFeatures
      );

      # No connectors, and no feature: each feature sends data to Anthropic for other
      # persons or purposes.
      homeDomains = sandboxSettings.agentDomains.claude;
      loginPages = sandboxSettings.loginPages.claude;
      loginCodePages = sandboxSettings.loginCodePages.claude;
    };

    codex = {
      # Codex's own sandbox for its commands. On Linux, it is bubblewrap, which needs
      # a user namespace, and the agents' sandbox refuses them (seccomp.py). On macOS,
      # it is Seatbelt, in nono's Seatbelt. The agents' sandbox does that work. The
      # agents' sandbox also updates Codex (`install`): the agent cannot change its
      # install.
      program = agents.codex {
        inherit (pkgs) nodejs;
        args = [
          "-c"
          ''sandbox_mode="danger-full-access"''
          "-c"
          "check_for_update_on_startup=false"
        ];
      };
      unsandboxed = agents.codex unsandboxed;

      unsandboxedConfigEnv = {
        var = "CODEX_HOME";
        dirPrefix = ".codex";
        credentials = "auth.json";
      };
      settings = [ ".codex" ];

      # The MCP servers and the `notify` command are in config.toml. It also changes
      # when the user trusts a project.
      watched.trees = [
        ".codex/config.toml"
        ".codex/skills"
      ];

      # The instructions of all projects. Codex reads the first of these that is not
      # empty, thus the override too. Not config.toml: Codex writes into it when the
      # user trusts a project.
      fixedFiles = {
        ".codex/AGENTS.override.md" = "";
        ".codex/AGENTS.md" = "";
      };

      # Codex sends the value of this key to the model as developer instructions.
      sessionInstructions.configKey = {
        flag = "-c";
        key = "developer_instructions";
      };

      domains = sandboxSettings.agentDomains.codex;
      loginPages = sandboxSettings.loginPages.codex;
    };

    agy = {
      # A command replaces the status line of agy. Turn off the terminal sandbox of
      # agy. On Linux, it needs a user namespace, and seccomp.py refuses user
      # namespaces. On macOS, it runs Seatbelt inside the Seatbelt of nono. The
      # sandbox of the agents already isolates agy.
      program = agents.agy.override {
        args = settingsArgs "agy-settings.json" {
          enableTerminalSandbox = false;

          statusLine = {
            type = "command";
            command = lib.getExe statusLine;
            enabled = true;
          };
        };
      };

      settings = [ ".gemini" ];

      resume = {
        flag = "--conversation";
        join = "equals";
      };

      # The instructions of all projects. agy reads both.
      fixedFiles = {
        ".gemini/GEMINI.md" = "";
        ".gemini/AGENTS.md" = "";
      };

      # agy has no flag for its system prompt. It reads AGENTS.md in each directory of
      # its workspace as a rule that is always on, and a rule goes into the system prompt.
      sessionInstructions.addDir = {
        flag = "--add-dir";
        file = "AGENTS.md";
      };

      # Its settings run a command for the title (`title`) and the status line
      # (`statusLine`), and allow commands (`permissions`). agy writes into them when
      # the user trusts a project, thus they are not fixed. config.json turns plugins
      # on. The MCP servers start commands, the hooks run commands, and the skills,
      # workflows and plugins go into the context.
      watched = {
        json = {
          ".gemini/antigravity-cli/settings.json" = [
            [ "title" ]
            [ "statusLine" ]
            [ "permissions" ]
          ];

          ".gemini/config/config.json" = [ [ "plugins" ] ];
        };

        trees = [
          ".gemini/config/mcp_config.json"
          ".gemini/config/hooks.json"
          ".gemini/config/skills"
          ".gemini/config/workflows"
          ".gemini/config/global_workflows"
          ".gemini/config/plugins"
        ];
      };

      # In print mode, agy does not read its input, thus the text comes in a
      # stream-json message. `-p` takes the prompt as its value, and agy drops it in
      # this mode: it gets an empty one. The small model: the summaries are short.
      summarizeProtocol = "agyStreamJson";

      summarizeArgs = [
        "--model"
        "gemini-4-hydrogen-low"
        "--input-format"
        "stream-json"
        "--output-format"
        "stream-json"

        # A text that starts with `/` is a slash command else.
        "--disable-slash-commands"

        # agy has no flag that removes its tools. These rules deny each kind of tool
        # action. `strict` asks for each other action, and in print mode agy denies
        # what it must ask for.
        "--settings"
        (builtins.toJSON {
          toolPermission = "strict";

          permissions.deny = [
            "command(*)"
            "mcp(*)"
            "read_file(*)"
            "write_file(*)"
            "read_url(*)"
            "execute_url(*)"
            "download_url(*)"

            # agy checks a command outside its own terminal sandbox with this kind.
            "unsandboxed(*)"
          ];
        })

        "-p"
        ""
      ];

      # As a worker, the prompt comes in a stream-json message too, and agy writes its
      # events as JSON lines. Its permissions are its own settings: in print mode, agy
      # denies an action that it must ask for.
      workerProtocol = "agyStreamJson";

      workerArgs = [
        "--input-format"
        "stream-json"
        "--output-format"
        "stream-json"
        "--disable-slash-commands"
        "-p"
        ""
      ];

      workerFlags.model = "--model";

      whyNoUnsandboxed = "its installer always installs into ~/.local, not into a directory of its own (programs.agent-sandbox.unsandboxedPrefix). An agy in ~/.local/bin can come before the sandbox's agy in PATH: then agy alone starts without the sandbox.";

      # Also the domains of each feature that is on (`programs.agent-sandbox.agy`).
      # The definitions merge: the lists of a domain join.
      domains = lib.mkMerge (
        [
          sandboxSettings.agentDomains.agy
        ]
        ++ lib.mapAttrsToList (
          name: feature: lib.mkIf config.programs.agent-sandbox.agy.${name} feature.domains
        ) sandboxSettings.agyFeatures
      );

      # No feature in home mode: Remote Control lets a remote client read the session.
      homeDomains = sandboxSettings.agentDomains.agy;
      loginPages = sandboxSettings.loginPages.agy;
    };
  };
}
