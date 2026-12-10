# Claude Code (`claude`), Codex (`codex`) and the Antigravity CLI (`agy`), each in a
# sandbox (agent-sandbox, agent-sandbox/scala/mains/AgentSandbox.scala): on Linux
# bubblewrap with nono, on macOS nono with Seatbelt.
# The sandbox shows the agent the project, and its own home (`programs.agent-sandbox.home`) in
# place of the user's. Each agent comes from its vendor (nix/lib/self-updating.nix): on the
# first use, npm (Claude Code, Codex) or the vendor's installer (agy) puts it into
# ~/.local of that home, in the install sandbox (`agents.<name>.install`). After that,
# the sandbox asks once a day whether to update it. The agent cannot change its install.
# The nixpkgs packages are late.
# An agent runs outside agent-sandbox only with `<agent>-mode unsandboxed`, or on a
# profile with `externallySandboxed = true`, from an install of its own
# (`unsandboxedPrefix`). See docs/agent-sandbox.md.
#
# This module does not need Home Manager: it uses only its own options, `lib` and
# `pkgs`. Its result is `programs.agent-sandbox.package`, with all the commands.
# home-manager.nix puts it into a Home Manager home, and standalone.nix builds it
# without Home Manager.
#
# - agents.nix: the agents (`programs.agent-sandbox.agents`).
# - profiles.nix: multiple login profiles per agent (`programs.agent-sandbox.profiles`).
# - sandbox.nix: the sandbox, and the commands of each agent.
# - modes.nix: the modes (`programs.agent-sandbox.modes`): what the agent gets in each.
# - host-commands.nix: the commands that a mode runs outside the sandbox (`system`,
#   `ssh`).
# - network.nix: nono's profile (`programs.agent-sandbox.nonoProfile`), the domains and
#   the TCP servers of all agents.
# - presets.nix: sets of domains that teams turn on or off.
# - approvals.nix: a dialog for a request to a domain that is not listed.
# - shared-mcp.nix: shared sandboxed HTTP MCP servers (`agent-mcp`).
# - git-ssh.nix: git in a session with `nix` fetches the listed repositories over ssh,
#   read-only (`programs.agent-sandbox.gitReadOnlyRepos`).
# - summarize.nix: `agent-summarize`, which asks the agents in a set order for a
#   summary of a text.
# - workers.nix: the workers of a boss agent (`<agent>-mode --worker <name>`,
#   `agent-worker`).
# - instance-entry.nix: an entry that names an agent, a profile and a mode
#   (summarize.nix, workers.nix).
# - lib.nix: the access to a domain (all requests, or only some).
# - home-paths.nix: the paths of the user's home (`~/...`) in the settings.
# - sandbox-settings.nix: what all agents get (paths, environment, network domains).
#
# The scripts are in two directories, by where they run. A script in `inside/` runs
# in the sandbox, thus the agent can change what it does or not run it. A check
# that keeps something from the agent goes into a script in `outside/`.
# - inside/java-network.sh, inside/ProxyAuthAgent.java: the Java programs' home and proxy.
# - inside/clipboard-request.sh, inside/wl-paste.sh, inside/xclip.sh,
#   inside/osascript.sh: the agent's commands that read the images of the clipboard
#   (`programs.agent-sandbox.clipboardImages`).
# - inside/seccomp.py: Linux: no user namespaces, no input into the terminal.
# - inside/status-line.sh: the status line of Claude Code and agy, with the sandbox
#   mode and the profile.
# - inside/request-dir.sh: `agent-request-dir`, which asks for directory access.
# - outside/clipboard-images-linux.sh, outside/clipboard-images-macos.sh: they give
#   the agent's clipboard commands only the images of the clipboard.
# - outside/approval-dialog-linux.sh, outside/approval-dialog-macos.sh: the dialog of
#   approvals.nix.
# - outside/dir-approval-dialog-linux.sh, outside/dir-approval-dialog-macos.sh: the
#   directory access dialog of approvals.nix.
# - outside/approval-paths-linux.sh, outside/approval-paths-macos.sh: the window of
#   approvals.nix for the paths that "Always allow" covers.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) types;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };
in
{
  imports = [
    ./agents.nix
    ./profiles.nix
    ./sandbox.nix
    ./modes.nix
    ./host-commands.nix
    ./network.nix
    ./presets.nix
    ./approvals.nix
    ./shared-mcp.nix
    ./git-ssh.nix
    ./summarize.nix
    ./workers.nix
  ];

  options.programs.agent-sandbox = {
    # Not Home Manager's `assertions`: this module does not need Home Manager.
    assertions = lib.mkOption {
      internal = true;
      default = [ ];

      description = ''
        The rules that the settings must obey. home-manager.nix and standalone.nix
        stop the evaluation with the message of each rule that is false.
      '';

      type = types.listOf (
        types.submodule {
          options = {
            assertion = lib.mkOption {
              type = types.bool;
              description = "Whether the settings obey the rule.";
            };

            message = lib.mkOption {
              type = types.str;
              description = "What is wrong when the rule is false.";
            };
          };
        }
      );
    };

    nonoPackage = lib.mkOption {
      type = types.package;

      description = ''
        nono, the sandbox in the sandbox (`packages/nono/package.nix`, with its patch).
        No default: older nixpkgs have an older nono, which does not know the settings
        of the profile.
      '';
    };

    programPackage = lib.mkOption {
      type = types.package;
      default = pkgs.callPackage ../../packages/agent-sandbox.nix { };
      defaultText = lib.literalMD "packages/agent-sandbox.nix, built with `pkgs`";

      description = ''
        The Scala Native program `agent-sandbox`, which the commands run. The flake's
        modules give the flake's own build, which its binary cache has.
      '';
    };

    linux.bwrap = lib.mkOption {
      type = types.strMatching "/.+";
      default = lib.getExe pkgs.bubblewrap;
      defaultText = lib.literalExpression "lib.getExe pkgs.bubblewrap";

      description = ''
        Linux: bubblewrap's program. On Ubuntu 23.10 and later, AppArmor lets only a
        program with a profile make the sandbox's namespaces: there, install the
        system's bubblewrap, give it a profile and set `"/usr/bin/bwrap"`
        (docs/linux.md).
      '';
    };

    shellPackages = lib.mkOption {
      type = types.listOf types.package;
      default = [ ];

      description = ''
        Programs for `agent-shell`, the shell in the sandbox (for example, file
        managers).
      '';
    };

    stateDir = lib.mkOption {
      type = homePaths.type;
      internal = true;
      readOnly = true;
      default = "~/.local/state/agent-sandbox";

      description = ''
        The state of the sandbox (nono's audit), outside the sandbox and outside the
        agents' home. Not the user's XDG_STATE_HOME: the settings do not know it
        (home-paths.nix).
      '';
    };

    reviewCommand = lib.mkOption {
      type = types.nonEmptyListOf types.str;
      default = [ (lib.getExe pkgs.jjui) ];
      defaultText = lib.literalExpression "[ (lib.getExe pkgs.jjui) ]";
      example = [
        "jj"
        "diff"
        "--from"
        "@-"
        "--to"
        "@"
      ];

      description = ''
        The command (program first, then its arguments) that shows the changes of an
        agent's `watched` files, when you answer `d` to the question before the
        start. It runs outside the sandbox, in a jj repository of the states that you
        accepted: `@-` is the state at the last start that you accepted, `@` the state
        now. On its PATH, jj comes first, and `JJ_CONFIG` is a fixed configuration
        (see docs/agent-sandbox.md).
      '';
    };

    trustedLinks = lib.mkOption {
      type = types.nullOr homePaths.type;
      default = null;
      example = "~/.local/state/home-manager/gcroots/current-home/home-files";

      description = ''
        A directory outside the agents' homes with the same paths as the user's home:
        the files that you installed there, for example with Home Manager (its module
        sets this option). An agent can change the links in its home. Thus the check
        of an agent's `watched` files records the target of each link. When a link at
        `~/<path>` and `<this directory>/<path>` both point to one file in the Nix
        store, the check records `<this directory>/<path>` instead. Thus a new
        generation of your files does not cause the question before the start. A link
        to another file still does. Null: the check records each target. The agents
        must not be able to change this directory.
      '';
    };

    home = lib.mkOption {
      type = homePaths.type;
      default = "~/.local/share/agent-sandbox/home";

      description = ''
        The home directory of the coding agents, in the user's home (`~/<path>`, see
        home-paths.nix). Inside the sandbox, this directory replaces the home of the
        user. The agents keep their logins, settings, history, installs and caches
        there.
      '';
    };

    allowUnsandboxed = lib.mkOption {
      type = types.bool;
      default = true;

      description = ''
        Whether each agent with an `unsandboxed` program has the mode
        `<name>-mode unsandboxed`, which runs it without the sandbox. Before it starts the
        agent, it shows the risks, and the user must type CONFIRM.
      '';
    };

    projectStore = lib.mkOption {
      type = homePaths.type;
      internal = true;
      readOnly = true;
      default = "~/.local/share/agent-sandbox/projects";

      description = ''
        Linux: the directory with the state of each project (`agents.<name>.projectState`),
        one directory for each project. Not in `programs.agent-sandbox.home`: a session
        sees only its own project's state, which the sandbox mounts into the agents' home.
      '';
    };

    unsandboxedPrefix = lib.mkOption {
      type = homePaths.type;
      internal = true;
      readOnly = true;
      default = "~/.local/share/agent-unsandboxed";

      description = ''
        The directory that the agents of `<name>-mode unsandboxed` install themselves into.
        Not in `programs.agent-sandbox.home`: an agent in the sandbox could change them there.
      '';
    };

    # One setting for each of `claudeFeatures` in sandbox-settings.nix.
    claude = lib.mapAttrs (
      _: feature: lib.mkEnableOption feature.description
    ) sandboxSettings.claudeFeatures;

    # One setting for each of `agyFeatures` in sandbox-settings.nix.
    agy = lib.mapAttrs (_: feature: lib.mkEnableOption feature.description) sandboxSettings.agyFeatures;

    enabledAgents = lib.mkOption {
      type = types.listOf (types.enum (lib.attrNames config.programs.agent-sandbox.agents));
      example = [ "claude" ];

      description = ''
        The agents that get their commands (the names in nix/module/agents.nix). It
        must not be empty. No default: an agent is on only when a setting names it. Thus an agent that a later
        release adds stays off. The definitions merge: a person can add agents to the
        list of a team.
      '';
    };

    agents = lib.mkOption {
      internal = true;

      description = ''
        The coding agents. Each one in `enabledAgents` gets the commands `<name>`,
        `<name>-mode` and `<name>-move-settings` (sandbox.nix).
      '';

      type = types.attrsOf (
        types.submodule (agent: {
          options = {
            program = lib.mkOption {
              type = types.package;
              description = "The agent's command (nix/lib/self-updating.nix).";
            };

            unsandboxed = lib.mkOption {
              type = types.nullOr types.package;
              default = null;

              description = ''
                The agent's command for `<name>-mode unsandboxed`, with an install in
                `programs.agent-sandbox.unsandboxedPrefix`. Null: the agent has no such command.
              '';
            };

            whyNoUnsandboxed = lib.mkOption {
              type = types.nullOr (types.strMatching "[a-z].*[.]");
              default = null;

              description = ''
                Why the agent has no `unsandboxed` command: `<name>-mode` shows it in its
                `--help`, and in its error for `<name>-mode unsandboxed`. It continues
                "<name> does not have the mode unsandboxed: ", thus it starts with a
                lowercase letter and ends with a period. Set it only when `unsandboxed`
                is null.
              '';
            };

            summarizeArgs = lib.mkOption {
              type = types.nullOr (types.listOf types.str);
              default = null;

              description = ''
                The arguments that make the agent answer one prompt and stop, without
                tools (`agent-summarize`, summarize.nix). `summarizeProtocol` says where
                the prompt and the text go. Null: the agent cannot be in
                `programs.agent-sandbox.summarize.order`.
              '';
            };

            summarizeProtocol = lib.mkOption {
              type = types.enum [
                "print"
                "agyStreamJson"
              ];

              default = "print";

              description = ''
                How `agent-summarize` gives the prompt and the text to the agent, and
                reads its answer. `print`: the prompt comes after `summarizeArgs`, the
                text comes on the agent's input, and the answer is all of its output.
                `agyStreamJson`: the prompt and the text come on the input as one
                message of agy's `--input-format stream-json`, and the answer is the
                `response` of the `result` event of `--output-format stream-json`. Use
                it for an agent that does not read its input in its print mode.
              '';
            };

            workerArgs = lib.mkOption {
              type = types.nullOr (types.listOf types.str);
              default = null;

              description = ''
                The arguments that make the agent do one prompt with its tools and stop,
                as a worker of a boss agent (workers.nix). `workerProtocol` says where the
                prompt goes and how the output is read. Null: the agent cannot be a
                worker.
              '';
            };

            workerProtocol = lib.mkOption {
              type = types.enum [
                "claudeStreamJson"
                "agyStreamJson"
              ];

              default = "claudeStreamJson";

              description = ''
                How agent-worker-host gives the prompt to a worker of this agent, and
                reads the result. `claudeStreamJson`: the prompt is the input, and the
                output is Claude Code's `--output-format stream-json`. `agyStreamJson`:
                the prompt is one message of agy's `--input-format stream-json`, and the
                output is agy's `--output-format stream-json`.
              '';
            };

            workerFlags =
              let
                flagOption =
                  what:
                  lib.mkOption {
                    type = types.nullOr (types.strMatching "--?[A-Za-z0-9-]+");
                    default = null;
                    description = "The agent's flag for ${what}. Null: the agent has none, thus a worker of it cannot set it.";
                  };
              in
              {
                model = flagOption "the model (`--model`)";
                effort = flagOption "the effort (`--effort`)";
                maxTurns = flagOption "the limit of turns (`--max-turns`)";
                permissionMode = flagOption "the permission mode (`--permission-mode`)";
                allowedTools = flagOption "the tools that it uses without a question (`--allowedTools`), with the patterns joined by commas";
              };

            systemPromptFlag = lib.mkOption {
              type = types.nullOr (types.strMatching "--?[A-Za-z0-9-]+");
              default = null;

              description = ''
                The agent's flag that adds a text to its system prompt
                (`--append-system-prompt`). A profile's `instructions` go after it.
                Null: the agent has none, thus its profiles cannot set `instructions`.
              '';
            };

            unsandboxedConfigEnv = lib.mkOption {
              default = null;

              description = ''
                The environment variable that sets the agent's config directory outside
                the sandbox, when the agent has profiles (`programs.agent-sandbox.profiles`).
                Null: the agent has no such variable.
              '';

              type = types.nullOr (
                types.submodule {
                  options = {
                    var = lib.mkOption {
                      type = types.strMatching "[A-Za-z_][A-Za-z0-9_]*";
                      description = "The environment variable's name (for example, CLAUDE_CONFIG_DIR).";
                    };

                    dirPrefix = lib.mkOption {
                      type = types.strMatching "[^/~].*";
                      description = "The directory prefix in the user's home: `~/<dirPrefix>-<profile>`.";
                    };

                    credentials = lib.mkOption {
                      type = types.nullOr (types.strMatching "[^/~].*");
                      default = null;
                      description = "The credentials file inside that directory, hidden from the home mode.";
                    };
                  };
                }
              );
            };

            readOnly = lib.mkOption {
              type = types.listOf homePaths.type;
              default = [ ];

              description = ''
                The paths of the user's real home (`~/<path>`) that the agent can read.
                They stay there when its settings move.
              '';
            };

            forwardPorts = lib.mkOption {
              type = types.listOf (types.strMatching "[A-Za-z_][A-Za-z0-9_]*");
              default = [ ];

              description = ''
                The environment variables with the ports of the host's loopback that the
                agent reaches (`Forwarding` in agent-sandbox).
              '';
            };

            domains = lib.mkOption {
              type = access.type;
              default = { };

              description = ''
                The network domains that only this agent reaches, with the requests that
                nono's proxy lets through (`agentDomains` in sandbox-settings.nix).
              '';
            };

            homeDomains = lib.mkOption {
              type = access.type;
              default = agent.config.domains;
              defaultText = lib.literalExpression "domains";

              description = ''
                The network domains of the agent in the home mode, which reads the
                user's home. Only those where the agent cannot send data to other
                persons (`sharingDomains` in sandbox-settings.nix).
              '';
            };

            loginPages = lib.mkOption {
              type = types.listOf (types.strMatching "https://[^?#[:space:]]+");
              default = [ ];

              description = ''
                The URLs (without the query) of the agent's login pages. The agent can
                open them in the user's browser (`loginPages` in sandbox-settings.nix).
              '';
            };

            loginCodePages = lib.mkOption {
              type = types.attrsOf (types.strMatching "https://[^?#[:space:]]+");
              default = { };

              description = ''
                For a login page in `loginPages`, the page that shows the code of the
                login, for the user to paste into the agent (`loginCodePages` in
                sandbox-settings.nix).
              '';
            };

            install = lib.mkOption {
              default = agent.config.program.install or null;
              defaultText = lib.literalMD "the `install` of `program` (nix/lib/self-updating.nix)";

              description = ''
                How the sandbox installs and updates the agent, in a sandbox of its
                own (`<name>-install`). In the other sandboxes, the agent cannot
                change its install. Null: the sandbox does not install it.
              '';

              type = types.nullOr (
                types.submodule {
                  options = {
                    program = lib.mkOption {
                      type = types.package;
                      description = "The command `install [<version>]` and `latest` (nix/lib/self-updating.nix).";
                    };

                    installed = lib.mkOption {
                      type = types.strMatching "[^/].*";
                      description = "The agent's program in the agents' home, relative to it.";
                    };

                    versions = lib.mkOption {
                      type = types.bool;
                      default = false;

                      description = ''
                        Whether `program` shows the installed version and the latest one
                        (`versions`). Else the sandbox installs the agent, but does not
                        look for updates.
                      '';
                    };
                  };
                }
              );
            };

            watched = lib.mkOption {
              default = { };

              description = ''
                The files in the agents' home that all sessions of all projects use,
                and that the agent can change: its MCP servers, skills and the like.
                Before the agent starts, the sandbox shows what changed since the last
                start, and asks whether to start it (`Main.checkWatched` in
                agent-sandbox). Thus a prompt injection in one project that leaves a
                change there does not go into the next session unseen.
              '';

              type = types.submodule {
                options = {
                  json = lib.mkOption {
                    type = types.attrsOf (types.listOf (types.listOf types.str));
                    default = { };

                    description = ''
                      JSON files (paths relative to the agents' home), each with the
                      keys of its watched values, outermost first. `"*"` stands for
                      each field of an object.
                    '';
                  };

                  trees = lib.mkOption {
                    type = types.listOf (types.strMatching "[^/].*");
                    default = [ ];
                    description = "Files and directories (relative to the agents' home) whose content the sandbox compares.";
                  };

                  summarized = lib.mkOption {
                    type = types.attrsOf (types.strMatching ".+[.]");
                    default = { };

                    description = ''
                      Directories in `trees` (relative to the agents' home) that the
                      agent's own program changes frequently, each with a message: what
                      writes into it, and the risk when an agent changes it. The
                      sandbox still compares each file in them. The report of the
                      changes shows the message once, and then a short line for each
                      file (changed, new or removed, its path in the directory),
                      without the hashes.
                    '';
                  };

                  ignore = lib.mkOption {
                    type = types.listOf (types.strMatching "[^/].*");
                    default = [ ];

                    description = ''
                      Files in `trees` (relative to the agents' home) that the sandbox
                      skips. A `*` segment matches one directory or file name. Use this
                      only for bookkeeping files that the agent does not read as
                      instructions or code.
                    '';
                  };

                  ignoreJson = lib.mkOption {
                    type = types.attrsOf (types.listOf (types.listOf types.str));
                    default = { };

                    description = ''
                      JSON files in `trees` (relative to the agents' home), each with
                      the key paths to skip, outermost first. A `*` segment in the file
                      path matches one directory or file name. A `"*"` key matches each
                      field of an object or each item of an array. The sandbox compares
                      all other fields of the file, and hashes the file when it is not
                      valid JSON.
                    '';
                  };
                };
              };
            };

            projectState = lib.mkOption {
              type = types.attrsOf (
                types.enum [
                  "nothing"
                  "pathName"
                ]
              );
              default = { };

              description = ''
                Linux: the directories of the agent in the agents' home (paths relative
                to it) of which each project has its own copy, in
                `programs.agent-sandbox.projectStore`: the transcripts, the memory and
                the history of the sessions. Thus a session cannot read the sessions of
                another project, nor change its memory. The value says what moves from
                the shared directory into a project's copy when the sandbox makes it:
                `"nothing"`, or `"pathName"`, the entry with the project's path as its
                name, with `-` for each character that is not a letter or a digit
                (Claude Code's names).

                macOS: Seatbelt cannot show a copy at the path of the directory, thus
                all projects share these directories. In a directory with
                `"pathName"`, the session reads and changes only its own project's
                entry. The others stay shared.
              '';
            };

            # An allowlist, not a list of the fields with commands: a new field of an
            # agent's release that runs a command shows, and does not pass silently.
            safeProjectSettings = lib.mkOption {
              type = types.attrsOf (
                types.attrsOf (types.either (types.enum [ true ]) (types.attrsOf (types.enum [ true ])))
              );
              default = { };

              example = {
                ".claude/settings.local.json" = {
                  model = true;
                  permissions.deny = true;
                };

                ".mcp.json" = { };
              };

              description = ''
                The JSON files of a project (paths relative to its root) that the agent
                reads as settings, each with the fields that are safe: they cannot run
                a command, load code, or let the agent do more without a question.
                `<name>-mode unsandboxed` shows each other field that is set before it
                starts the agent, also a field that is not known: an agent in the
                sandbox can change these files, and some are not in the diff
                (.gitignore). `true` makes the field safe with all of its value. An
                attribute set makes only these fields of its object safe, and the
                others show. A file with no safe fields (`{ }`) shows all of its
                fields.
              '';
            };

            fixedFiles = lib.mkOption {
              type = types.attrsOf types.str;
              default = { };

              description = ''
                The files of the agent in the agents' home (paths relative to it) that
                the agent reads but cannot change: its settings and instructions. They
                apply to all later sessions of all projects. Thus a prompt injection
                that changes them (for example, a hook in the settings) would stay
                after the session. The value is the text of a file that does not
                exist yet: the sandbox makes it before it starts, thus the agent cannot
                make it either. Change these files outside the sandbox, in
                `programs.agent-sandbox.home`.
              '';
            };

            sessionInstructions =
              let
                flagType = types.strMatching "--?[A-Za-z0-9-]+";
              in
              lib.mkOption {
                type = types.nullOr (
                  types.attrTag {
                    flag = lib.mkOption {
                      type = flagType;
                      description = "A flag that adds its value to the system prompt (Claude Code: `--append-system-prompt`).";
                    };

                    configKey = lib.mkOption {
                      description = ''
                        A flag that sets a key of the configuration for this session
                        only, as `<key>=<value>`, with the text as a TOML string (Codex:
                        `-c developer_instructions=...`).
                      '';

                      type = types.submodule {
                        options = {
                          flag = lib.mkOption {
                            type = flagType;
                            description = "The flag (`-c`).";
                          };

                          key = lib.mkOption {
                            type = types.strMatching "[A-Za-z0-9_]+([.][A-Za-z0-9_]+)*";
                            description = "The key (`developer_instructions`).";
                          };
                        };
                      };
                    };

                    addDir = lib.mkOption {
                      description = ''
                        A flag that adds a directory to the workspace of the agent. The
                        sandbox writes the text into `file` in a directory of the session,
                        and gives that directory with the flag. The agent reads `file`
                        there as its instructions (agy: `--add-dir`, `AGENTS.md`).
                      '';

                      type = types.submodule {
                        options = {
                          flag = lib.mkOption {
                            type = flagType;
                            description = "The flag (`--add-dir`).";
                          };

                          file = lib.mkOption {
                            # A name in the directory: no `/`, not `.` or `..`.
                            type = types.strMatching "[A-Za-z0-9_-][A-Za-z0-9_.-]*";
                            description = "The name of the file (`AGENTS.md`).";
                          };
                        };
                      };
                    };
                  }
                );
                default = null;

                description = ''
                  How the agent gets, at each start, a text that tells it what its mode
                  and flags give it: the files, the network, the Nix daemon, the
                  commands of the system and the hosts. Then it can tell the user
                  which flag a task needs. The text is for this session only: two
                  sessions in different modes do not share it. Null: the agent does
                  not get the text.
                '';
              };

            settings = lib.mkOption {
              type = types.listOf (types.strMatching "[^/].*");

              description = ''
                The paths, relative to a home, where the agent keeps its settings, logins
                and history.
              '';
            };

            resume = lib.mkOption {
              default = null;

              description = ''
                How to resume a session of this agent. When set, interactive sessions save
                the session ID from the status line and print a copy-pasteable resume
                command after the agent exits. Null: do not print a resume command.
              '';

              type = types.nullOr (
                types.submodule {
                  options = {
                    flag = lib.mkOption {
                      type = types.strMatching "--?[A-Za-z0-9-]+";
                      description = "The agent option that resumes a session by ID (for example, `--resume` or `--conversation`).";
                    };

                    join = lib.mkOption {
                      type = types.enum [
                        "space"
                        "equals"
                      ];

                      default = "space";
                      description = "How to join the option and the session ID: `space` (`--resume <id>`) or `equals` (`--conversation=<id>`).";
                    };
                  };
                }
              );
            };
          };
        })
      );
    };
  };

  config.programs.agent-sandbox.assertions = [
    {
      assertion = config.programs.agent-sandbox.enabledAgents != [ ];
      message = "programs.agent-sandbox.enabledAgents is empty: name the agents to turn on (${lib.concatStringsSep ", " (lib.attrNames config.programs.agent-sandbox.agents)}).";
    }

    {
      assertion =
        let
          inherit (config.programs.agent-sandbox) home projectStore;
        in
        !(lib.hasPrefix "${home}/" "${projectStore}/") && !(lib.hasPrefix "${projectStore}/" "${home}/");
      message = "programs.agent-sandbox.home and the state of the projects (projectStore) must not be in each other: a session would see the state of all projects.";
    }

    {
      assertion =
        !(lib.hasPrefix "${config.programs.agent-sandbox.home}/" "${config.programs.agent-sandbox.unsandboxedPrefix}/");
      message = "programs.agent-sandbox.home has the installs of the unsandboxed agents: an agent in the sandbox could change them.";
    }
  ]
  ++ lib.concatLists (
    lib.mapAttrsToList (
      name: agent:
      map (page: {
        assertion = lib.elem page agent.loginPages;
        message = "programs.agent-sandbox.agents.${name}.loginCodePages: ${page} is not in its loginPages.";
      }) (lib.attrNames agent.loginCodePages)
    ) config.programs.agent-sandbox.agents
  )
  ++ lib.concatLists (
    lib.mapAttrsToList (
      name: agent:
      map (dir: {
        assertion =
          !lib.hasPrefix "/" dir
          && !lib.hasSuffix "/" dir
          && lib.any (tree: lib.hasPrefix "${tree}/" "${dir}/") agent.watched.trees;
        message = "programs.agent-sandbox.agents.${name}.watched.summarized: ${dir} is not a relative path in its watched.trees, without a / at the end.";
      }) (lib.attrNames agent.watched.summarized)
    ) config.programs.agent-sandbox.agents
  )
  ++ lib.concatLists (
    lib.mapAttrsToList (
      name: agent:
      let
        isInTrees =
          path:
          path != ""
          && !lib.hasPrefix "/" path
          && !lib.hasSuffix "/" path
          && lib.all (part: part != "" && part != "." && part != "..") (lib.splitString "/" path)
          && lib.any (tree: lib.hasPrefix "${tree}/" "${path}/") agent.watched.trees;
      in
      map (path: {
        assertion = isInTrees path;
        message = "programs.agent-sandbox.agents.${name}.watched.ignore: ${path} is not a relative path in its watched.trees, without \".\", \"..\", \"//\" or a trailing /.";
      }) agent.watched.ignore
      ++ lib.mapAttrsToList (path: keysList: {
        assertion = isInTrees path && lib.all (keys: keys != [ ]) keysList;
        message = "programs.agent-sandbox.agents.${name}.watched.ignoreJson: ${path} must be a relative path in its watched.trees with non-empty key paths.";
      }) agent.watched.ignoreJson
    ) config.programs.agent-sandbox.agents
  )
  ++ lib.concatLists (
    lib.mapAttrsToList (
      name: agent:
      map (path: {
        assertion =
          path != ""
          && !lib.hasPrefix "/" path
          && lib.all (part: part != "" && part != "." && part != "..") (lib.splitString "/" path);
        message = "programs.agent-sandbox.agents.${name}.fixedFiles: ${path} is not a path in the agents' home (\"<dir>/<file>\", without \".\", \"..\" or \"//\").";
      }) (lib.attrNames agent.fixedFiles)
    ) config.programs.agent-sandbox.agents
  )
  ++ lib.mapAttrsToList (name: agent: {
    assertion = (agent.unsandboxed == null) != (agent.whyNoUnsandboxed == null);
    message = "programs.agent-sandbox.agents.${name}: set one of unsandboxed and whyNoUnsandboxed.";
  }) config.programs.agent-sandbox.agents;
}
