# The check of `gitReadOnlyRepos` (nix/module/git-ssh.nix), without the sandbox and
# without a VM: git fetches through agent-git-ssh and agent-git-ssh-host, and ssh is
# fake-ssh.sh. git-ssh.sh says what it checks. `configOf` evaluates the module with
# one more module and all agents (tests/default.nix).
{ pkgs, configOf }:
let
  inherit (pkgs) lib;

  fakeSsh = pkgs.writeShellApplication {
    name = "ssh";
    runtimeInputs = [ pkgs.git ];
    text = builtins.readFile ./fake-ssh.sh;
  };

  inherit
    (configOf {
      programs.agent-sandbox = {
        sshPackage = fakeSsh;
        gitReadOnlyRepos."example.com/owner/repo.git" = { };
      };
    })
    gitSsh
    ;

  # A request of agent-git-ssh with git's arguments `args`, as one JSON line.
  requests =
    name: list:
    pkgs.writeText "git-ssh-${name}" (
      lib.concatMapStrings (
        args:
        builtins.toJSON {
          inherit args;
          gitProtocol = "version=2";
        }
        + "\n"
      ) list
    );

  fetch = "git-upload-pack '/owner/repo.git'";

  # Each of these must get `ERR`: options that run a command, forward a port or read
  # other settings or keys, other commands, a path with other characters, more words.
  refused = requests "refused" [
    [
      "-o"
      "ProxyCommand=touch /tmp/owned"
      "git@example.com"
      fetch
    ]
    [
      "-oProxyCommand=touch /tmp/owned"
      "git@example.com"
      fetch
    ]
    [
      "-o"
      "LocalCommand=touch /tmp/owned"
      "git@example.com"
      fetch
    ]
    [
      "-L"
      "8080:localhost:80"
      "git@example.com"
      fetch
    ]
    [
      "-R"
      "8080:localhost:80"
      "git@example.com"
      fetch
    ]
    [
      "-D"
      "1080"
      "git@example.com"
      fetch
    ]
    [
      "-F"
      "/tmp/config"
      "git@example.com"
      fetch
    ]
    [
      "-i"
      "/tmp/key"
      "git@example.com"
      fetch
    ]
    [
      "-4"
      "-6"
      "git@example.com"
      fetch
    ]
    [
      "--"
      "-oProxyCommand=touch /tmp/owned"
      fetch
    ]
    [
      "git@example.com"
      "git-receive-pack '/owner/repo.git'"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/other.git'"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/repo.git'; touch /tmp/owned"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/repo.git' | touch /tmp/owned"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/repo.git'\ntouch /tmp/owned"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/$(touch /tmp/owned).git'"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/`touch /tmp/owned`.git'"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/../owner/repo.git'"
    ]
    [
      "git@example.com"
      "git-upload-pack '/owner/repo.git"
    ]
    [
      "git@example.com"
      fetch
      "more"
    ]
    [ "git@example.com" ]
    [
      "git@example.com;touch /tmp/owned"
      fetch
    ]
    [
      "other@example.com"
      fetch
    ]
    [
      "-p"
      "2222"
      "git@example.com"
      fetch
    ]
  ];

  # Each of these must get `OK`: what git gives, with and without the leading `/`.
  allowed = requests "allowed" [
    [
      "-o"
      "SendEnv=GIT_PROTOCOL"
      "git@example.com"
      fetch
    ]
    [
      "-o"
      "SendEnv=GIT_PROTOCOL"
      "-p"
      "22"
      "git@example.com"
      "git-upload-pack 'owner/repo.git'"
    ]
    [
      "example.com"
      "git-upload-pack /owner/repo.git"
    ]
  ];
in
pkgs.runCommand "git-ssh"
  {
    nativeBuildInputs = [
      pkgs.git
      pkgs.socat
    ];

    RECEIVER = lib.getExe gitSsh.receiver;
    CLIENT = lib.getExe gitSsh.client;
    SOCKET = gitSsh.socket;
    ANSWER_WAIT = gitSsh.answerWait;
    REFUSED = refused;
    ALLOWED = allowed;
  }
  ''
    bash -euo pipefail ${./git-ssh.sh}
  ''
