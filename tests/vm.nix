# A NixOS VM in which a user runs `agent-shell claude` (the package of standalone.nix,
# no Home Manager), and vm.py checks what the sandbox shows and lets through. The
# machine has an ssh server for a mode with ssh, for git over ssh (`gitReadOnlyRepos`),
# and for ssh and scp to a host (`--ssh-linux`, `--scp`). A worker without the sandbox
# (mock-worker.sh) is for a boss with `--worker`.
{
  pkgs,
  mkAgentSandbox,
  allAgents,
}:
let
  fakeMcp = pkgs.writers.writePython3Bin "fake-mcp" { } (builtins.readFile ./fake-mcp.py);

  commands = mkAgentSandbox {
    inherit pkgs;
    modules = [
      allAgents
      {
        programs.agent-sandbox.shellPackages = [
          pkgs.curl
          pkgs.python3
        ]
        # A 32-bit program: vm.py checks that the seccomp filter does not kill it.
        ++ pkgs.lib.optional pkgs.stdenv.hostPlatform.isx86_64 (
          pkgs.runCommand "unshare32" { } ''
            mkdir -p $out/bin
            ln -s ${pkgs.pkgsi686Linux.util-linux}/bin/unshare $out/bin/unshare32
          ''
        );
      }

      # A dialog that answers without a person: it allows allowed.test and narrow.test
      # for the session, always allows always.test, always denies never.test, and
      # denies the other domains. vm.py reads what it asked (the title has the method and the domain of
      # an HTTPS request, or the domain and the port of another connection).
      {
        # "Always allow" for always.test covers /a/**, the other paths only themselves.
        # On a remote host, "Always allow" for `head` covers it with all arguments on all
        # hosts.
        programs.agent-sandbox.approvals.pathEditor = pkgs.writeShellApplication {
          name = "test-approval-paths";
          text = ''
            case "$4" in
              /a/*) echo "/a/**" ;;
              "ro-self head "*) echo "* head **" ;;
              *) echo "$4" ;;
            esac
          '';
        };

        # Rules in Nix: they do not ask. A deny rule for some paths makes an answer for
        # the session (narrow.test) apply to one request only.
        programs.agent-sandbox.approvals.rules.claude = {
          "ruled.test:443" = {
            allow = [
              {
                method = "GET";
                path = "/ok/**";
              }
              { method = "POST"; }
            ];

            deny = [
              {
                method = "GET";
                path = "/ok/no/**";
              }
            ];
          };

          "narrow.test:443".deny = [
            {
              method = "GET";
              path = "/secret/**";
            }
          ];
        };

        programs.agent-sandbox.approvals.dialog = pkgs.writeShellApplication {
          name = "test-approval-dialog";
          text = ''
            echo "$2" >> /tmp/approval-asked
            case "$2" in
              *allowed.test* | *narrow.test*) echo allow-session ;;
              *always.test*) echo allow-always ;;
              *never.test*) echo deny-always ;;
              *) echo deny ;;
            esac
          '';
        };

        programs.agent-sandbox.approvals.dirs.rules.claude = {
          allProjects = {
            readOnly = [ "/tmp/nix-dir-ro" ];
            deny = [ "/tmp/nix-dir-denied" ];
          };
        };

        programs.agent-sandbox.approvals.dirs.dialog = pkgs.writeShellApplication {
          name = "test-dir-approval-dialog";
          text = ''
            echo "$2" >> /tmp/dir-approval-asked
            case "$2" in
              *once-dir*) echo allow-once ;;
              *project-ro* | *project-rw* | */.config) echo allow-project ;;
              *always-dir*) echo allow-always ;;
              *never-dir*) echo deny-always ;;
              *) echo deny ;;
            esac
          '';
        };
      }

      # ssh (`--ssh-linux`) and scp (`--scp`) to the machine itself: a dialog that
      # answers without a person, by the command or the copy in its text. vm.py reads
      # what it asked. And rules in Nix: a deny rule wins over a read-only command.
      {
        programs.agent-sandbox.approvals.ssh.dialog = pkgs.writeShellApplication {
          name = "test-ssh-approval-dialog";
          text = ''
            asked=$(printf '%s\n' "$3" | sed -n 3p)
            # A copy with scp: the answer comes from the name of the file.
            case "$asked" in
              "upload "* | "download "*)
                printf '%s\n' "$asked" >> /tmp/scp-approval-asked
                case "$asked" in
                  *once*) echo allow-once ;;
                  *session*) echo allow-session ;;
                  *never*) echo deny-always ;;
                  *always*) echo allow-always ;;
                  *) echo deny ;;
                esac
                exit 0
                ;;
            esac
            printf '%s\n' "$asked" >> /tmp/ssh-approval-asked
            case "$asked" in
              "head "*) echo allow-always ;;
              id) echo deny-always ;;
              whoami) echo allow-once ;;
              date) echo allow-session ;;
              "uname -a") echo deny-session ;;
              *) echo deny ;;
            esac
          '';
        };

        programs.agent-sandbox.approvals.ssh.rules.claude.ro-self = {
          allow = [ [ "hostname" ] ];

          deny = [
            [
              "df"
              "-i"
              "**"
            ]
          ];
        };
      }

      # scp: a download of a directory and a raw SFTP client in the home go through
      # without a dialog, an upload into ~/scp-denied never.
      {
        programs.agent-sandbox.approvals.scp.rules.claude.ro-self = {
          allow = [
            {
              direction = "download";
              recursive = true;
              local = "/**";
              remote = "~/scp-allowed";
            }

            {
              direction = "download";
              recursive = true;
              local = "/**";
              remote = "~";
            }
          ];

          deny = [
            {
              direction = "upload";
              recursive = true;
              local = "/**";
              remote = "~/scp-denied/**";
            }
          ];
        };
      }

      # A mode with ssh to the machine itself (vm.py makes the key).
      {
        programs.agent-sandbox.modes.remote = {
          use = "a test of ssh.";

          ssh.self = {
            host = "localhost";
            user = "alice";
            key = "~/.ssh/agent-remote";
          };
        };
      }

      # A repository that git fetches over ssh from the machine itself, with the key of
      # the mode `remote` (vm.py makes the repositories).
      {
        programs.agent-sandbox.gitReadOnlyRepos."localhost/home/alice/repos/listed.git" = {
          user = "alice";
          identityFile = "~/.ssh/agent-remote";
        };
      }

      # An agent that installs without the network (fake-install.sh). Its program
      # runs its argument in bash. Also a profiled agent with two profiles.
      {
        programs.agent-sandbox = {
          enabledAgents = [
            "fake"
            "profiled"
            "mockworker"
          ];

          profiles.profiled = {
            one.default = true;
            two = { };
            external.externallySandboxed = true;
          };

          # The worker of a boss (`fake-mode --worker mock`): a profile without the
          # sandbox, as an agent in an outside sandbox has.
          profiles.mockworker = {
            box.default = true;
            ext.externallySandboxed = true;
          };

          workers.mock = {
            agent = "mockworker";
            profile = "ext";
            maxTurns = 5;
            timeoutSeconds = 120;
            maxRunsPerSession = 4;
            promptPreamble = "PREAMBLE";
          };

          agents.mockworker =
            let
              mock = pkgs.writeShellScriptBin "mockworker" (builtins.readFile ./mock-worker.sh);
            in
            {
              program = mock;
              unsandboxed = mock;
              settings = [ ".mockworker" ];
              workerArgs = [ "-p" ];
              workerFlags.maxTurns = "--max-turns";

              resume = {
                flag = "--resume";
                join = "space";
              };
            };

          # vm.py puts the files of a Home Manager generation there.
          trustedLinks = "~/trusted";

          # Plain text that the test can read, from the jj that the review puts first on
          # PATH.
          reviewCommand = [
            "jj"
            "diff"
            "--git"
            "--no-pager"
            "--color=never"
            "--from"
            "@-"
            "--to"
            "@"
          ];

          agents.fake = {
            program = pkgs.writeShellScriptBin "fake" ''exec ${pkgs.bash}/bin/bash -c "$1"'';
            settings = [ ".fake" ];
            homeDomains."fake.test" = (import ../nix/module/lib.nix { inherit (pkgs) lib; }).readOnly;

            watched = {
              json.".fake.json" = [
                [
                  "projects"
                  "*"
                  "mcpServers"
                ]
              ];

              trees = [ ".fake/skills" ];
              summarized.".fake/skills/synced" = "The fake agent syncs these skills.";
              ignore = [ ".fake/skills/synced/*/.last-complete-round" ];

              ignoreJson.".fake/skills/synced/*/manifest.json" = [
                [ "lastUpdated" ]
                [
                  "skills"
                  "*"
                  "updatedAt"
                ]
              ];
            };
            unsandboxed = pkgs.writeShellScriptBin "fake-unsandboxed" "echo started without the sandbox";

            resume = {
              flag = "--conversation";
              join = "equals";
            };

            install = {
              program = pkgs.writeShellScriptBin "fake-install" (builtins.readFile ./fake-install.sh);
              installed = ".local/bin/fake";
              versions = true;
            };
          };

          agents.profiled = {
            program = pkgs.writeShellScriptBin "profiled" ''exec ${pkgs.bash}/bin/bash -c "$1"'';
            unsandboxed = pkgs.writeShellScriptBin "profiled-unsandboxed" ''
              if [ "$#" -gt 0 ]; then
                exec ${pkgs.bash}/bin/bash -c "$1"
              fi
              echo "config=$PROFILED_CONFIG_DIR mode=$AGENT_SANDBOX_MODE profile=$AGENT_SANDBOX_PROFILE"
            '';
            settings = [ ".profiled" ];

            resume = {
              flag = "--resume";
              join = "space";
            };

            unsandboxedConfigEnv = {
              var = "PROFILED_CONFIG_DIR";
              dirPrefix = ".profiled";
              credentials = "creds.json";
            };
          };

          sharedMcp.fake.command = [ (pkgs.lib.getExe fakeMcp) ];
        };
      }

      # The mode unsandboxed of the fake agent checks the project's settings with the
      # safe fields of Claude Code.
      (
        { config, ... }:
        {
          programs.agent-sandbox.agents.fake = {
            inherit (config.programs.agent-sandbox.agents.claude) safeProjectSettings;
          };
        }
      )
    ];
  };
in
pkgs.testers.runNixOSTest {
  name = "agent-sandbox";

  nodes.machine = {
    imports = [ ../nix/nixos.nix ];
    users.users.alice.isNormalUser = true;

    # A user on the ssh server whose shell is not a POSIX shell: it prints its own text
    # for each command. `--ssh-linux` refuses such a host.
    users.users.bob = {
      isNormalUser = true;

      shell = (pkgs.writeShellScriptBin "not-a-posix-shell" "printf 'Linux\\nnot a POSIX shell\\n'") // {
        shellPath = "/bin/not-a-posix-shell";
      };
    };

    # A user on the ssh server with ssh but without SFTP: its key runs this command
    # (`command=` in authorized_keys), which refuses the subsystem `sftp`.
    users.users.carol.isNormalUser = true;

    environment.etc."no-sftp".source = pkgs.writeShellScript "no-sftp" ''
      case "$SSH_ORIGINAL_COMMAND" in
        *sftp*) echo "no SFTP here" ;;
        *) exec /bin/sh -c "$SSH_ORIGINAL_COMMAND" ;;
      esac
    '';

    # Three files in the Nix store, for the links of `trustedLinks`: two generations of
    # a skill, and a skill of an agent.
    environment.etc."skill-a".source = pkgs.writeText "skill-a" "a";
    environment.etc."skill-b".source = pkgs.writeText "skill-b" "b";
    environment.etc."skill-c".source = pkgs.writeText "skill-c" "c";

    environment.systemPackages = [
      commands
      pkgs.git
      pkgs.jdk_headless
      pkgs.python3
    ];

    # For the mode `remote`, git over ssh and `--ssh-linux`.
    services.openssh.enable = true;

    virtualisation.memorySize = 2048;
  };

  testScript = builtins.readFile ./vm.py;
}
