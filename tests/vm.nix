# A NixOS VM in which a user runs `agent-shell` (the package of standalone.nix, no
# Home Manager), and vm.py checks what the sandbox shows and lets through. The machine
# has an ssh server for a mode with ssh.
{
  pkgs,
  mkAgentSandbox,
  allAgents,
}:
let
  commands = mkAgentSandbox {
    inherit pkgs;
    modules = [
      allAgents
      {
        programs.agent-sandbox.shellPackages = [
          pkgs.curl
          pkgs.python3
        ];
      }

      # A dialog that answers without a person: it allows allowed.test once, and
      # denies the other domains. vm.py reads what it asked.
      {
        programs.agent-sandbox.approvals.dialog = pkgs.writeShellApplication {
          name = "test-approval-dialog";
          text = ''
            echo "$3" >> /tmp/approval-asked
            case "$3" in
              *allowed.test*) echo once ;;
              *) echo deny ;;
            esac
          '';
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

      # An agent that installs without the network (fake-install.sh). Its program
      # runs its argument in bash. Also a profiled agent with two profiles.
      {
        programs.agent-sandbox = {
          enabledAgents = [
            "fake"
            "profiled"
          ];

          profiles.profiled = {
            one.default = true;
            two = { };
            external.externallySandboxed = true;
          };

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
            };
            unsandboxed = pkgs.writeShellScriptBin "fake-unsandboxed" "echo started without the sandbox";

            install = {
              program = pkgs.writeShellScriptBin "fake-install" (builtins.readFile ./fake-install.sh);
              installed = ".local/bin/fake";
              versions = true;
            };
          };

          agents.profiled = {
            program = pkgs.writeShellScriptBin "profiled" ''exec ${pkgs.bash}/bin/bash -c "$1"'';
            unsandboxed = pkgs.writeShellScriptBin "profiled-unsandboxed" ''echo "config=$PROFILED_CONFIG_DIR"'';
            settings = [ ".profiled" ];

            unsandboxedConfigEnv = {
              var = "PROFILED_CONFIG_DIR";
              dirPrefix = ".profiled";
              credentials = "creds.json";
            };
          };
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

    environment.systemPackages = [
      commands
      pkgs.git
      pkgs.jdk_headless
    ];

    # For the mode `remote`.
    services.openssh.enable = true;

    virtualisation.memorySize = 2048;
  };

  testScript = builtins.readFile ./vm.py;
}
