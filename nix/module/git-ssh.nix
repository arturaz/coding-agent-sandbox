# Read-only git over ssh (`programs.agent-sandbox.gitReadOnlyRepos`): in a session with
# the Nix daemon (`nix`, the flag `--nix`), git in the sandbox fetches these
# repositories over ssh, for example a flake input `git+ssh://`. ssh runs outside the
# sandbox. The agent gets no key, no ssh agent and no port 22. git's ssh in the
# sandbox (`agent-git-ssh`) sends git's arguments to a socket, and `agent-git-ssh-host`
# outside the sandbox lets ssh run only `git-upload-pack` (a fetch, not a push) of a
# listed repository (agent-sandbox/scala/mains/AgentGitSsh.scala). See
# docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  cfg = config.programs.agent-sandbox;
  homePaths = import ./home-paths.nix { inherit lib; };
  inherit (lib) types;

  scriptsCommand = import ../lib/scripts-command.nix {
    inherit pkgs lib;
    package = cfg.programPackage;
  };

  # `<host>/<path>`. A part of the path is not `.` or `..`, and has no character that a
  # shell or ssh reads (`SshArgs` in agent-git-ssh-host has the same rule).
  segment = "[A-Za-z0-9_][A-Za-z0-9._-]*";
  repoPattern = "[A-Za-z0-9][A-Za-z0-9.-]*/${segment}(/${segment})*";

  # After git closed its input, the server can still send data: the rest of a large
  # pack.
  answerWait = 300;

  repo = types.submodule {
    options = {
      user = lib.mkOption {
        type = types.strMatching "[a-z_][a-z0-9_.-]*";
        default = "git";
        description = "The user on the ssh server. A URL with another user fails.";
      };

      port = lib.mkOption {
        type = types.port;
        default = 22;
        description = "The port of the ssh server. A URL with another port fails.";
      };

      identityFile = lib.mkOption {
        type = types.nullOr homePaths.type;
        default = null;
        example = "~/.ssh/agent-sandbox/flake-inputs";

        description = ''
          The private key for this repository (`~/<path>`), without a passphrase. Then
          ssh uses only this key, and not your ssh settings or your ssh agent. It must
          be in a path of `homeHidden`, thus the home mode cannot read it. Null: ssh uses
          your ssh settings and your ssh agent, as your own git does.
        '';
      };
    };
  };
in
{
  options.programs.agent-sandbox = {
    gitReadOnlyRepos = lib.mkOption {
      type = types.attrsOf repo;
      default = { };
      example = lib.literalExpression ''{ "github.com/owner/repo.git" = { }; }'';

      description = ''
        The git repositories that git in the sandbox can fetch over ssh, by
        `<host>/<path>`, as the URL has them: `git+ssh://git@github.com/owner/repo.git`
        and `git@github.com:owner/repo.git` are both `github.com/owner/repo.git`. Only
        in a session with the Nix daemon (`nix`, the flag `--nix`). ssh runs outside the
        sandbox, with your keys, and runs only `git-upload-pack` of these repositories:
        the agent can fetch them, but cannot push or run another command on the server.
      '';
    };

    sshPackage = lib.mkOption {
      type = types.package;
      default = pkgs.openssh;
      defaultText = lib.literalExpression "pkgs.openssh";
      description = "The ssh that fetches the repositories of `gitReadOnlyRepos`, outside the sandbox.";
    };

    gitSsh = lib.mkOption {
      type = types.attrs;
      internal = true;
      readOnly = true;

      description = ''
        The commands of `gitReadOnlyRepos` (sandbox.nix): `receiver` outside the
        sandbox, `client` (git's `GIT_SSH_COMMAND`) in it, the name of their socket in
        `$AGENT_SANDBOX_SOCKETS`, and how long socat waits for the server.
      '';

      default = rec {
        socket = "git-ssh.sock";
        inherit answerWait;

        receiver = scriptsCommand {
          name = "agent-git-ssh-host";
          completions = false;

          settings = {
            repos = cfg.gitReadOnlyRepos;
            ssh = lib.getExe cfg.sshPackage;

            # Outside the agents' home (`stateDir`): the agent cannot read it.
            log = "${cfg.stateDir}/git-ssh.log";
          };
        };

        client = scriptsCommand {
          name = "agent-git-ssh";
          passArgs = true;
          settings = {
            inherit socket answerWait;
            socat = lib.getExe pkgs.socat;
          };
        };

        # git runs `GIT_SSH_COMMAND` with the arguments of OpenSSH's ssh
        # (`GIT_SSH_VARIANT`). Without it, git first runs the command with `-G` to find
        # out which ssh it is.
        env = {
          GIT_SSH_COMMAND = lib.getExe client;
          GIT_SSH_VARIANT = "ssh";
        };
      };
    };
  };

  config.programs.agent-sandbox.assertions = lib.concatLists (
    lib.mapAttrsToList (
      name: r:
      [
        {
          assertion = builtins.match repoPattern name != null;
          message = "programs.agent-sandbox.gitReadOnlyRepos.\"${name}\": the name must be <host>/<path> and match ${repoPattern}.";
        }
      ]
      ++ lib.optional (r.identityFile != null) {
        assertion = homePaths.isHidden cfg.homeHidden r.identityFile;
        message = "programs.agent-sandbox.gitReadOnlyRepos.\"${name}\".identityFile: ${r.identityFile} must be in a path of programs.agent-sandbox.homeHidden (for example ~/.ssh), thus the home mode does not show it.";
      }
    ) cfg.gitReadOnlyRepos
  );
}
