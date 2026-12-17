# The approval of requests to domains that are not listed (`programs.agent-sandbox.approvals`),
# of requests to access directories outside the project (`approvals.dirs`), and of
# commands on remote hosts (`approvals.ssh`), and of copies with scp (`approvals.scp`).
# For network requests, nono's proxy holds the request and asks agent-approve
# (scala/mains/AgentApprove.scala), outside the sandbox. For directories,
# `agent-request-dir` inside the sandbox asks agent-dir-approve
# (scala/mains/AgentDirApprove.scala), and approved grants take effect on the next
# session start. For a command on a remote host of `--ssh-linux` or `--ssh-macos`
# that is not read-only (`approvals.ssh`), and for each copy with scp to or from a host
# of `--scp`, `--ssh-linux` or `--ssh-macos` (`approvals.scp`), agent-host-command
# (scala/mains/AgentHostCommand.scala) asks outside the sandbox. `agent-approvals`
# (scala/mains/AgentApprovals.scala) prints the saved network, directory and ssh rules
# as Nix. See docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) types;
  top = config.programs.agent-sandbox;
  cfg = top.approvals;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };

  scriptsCommand = import ../lib/scripts-command.nix {
    inherit pkgs lib;
    package = top.programPackage;
  };

  # The agents and profiles that have rules: each instance (profiles.nix).
  instances = lib.attrNames top.agentInstances;

  # The paths of a rule, as `PathPattern.parse` in agent-approve: from `/`, without
  # spaces and other glob characters, `**` only as a whole segment.
  segment = ''(\*\*|(\*?[^]/*[:space:]?#{}[\\"])*\*?)'';
  pathPattern = types.strMatching "/|(/${segment})+";

  rule = types.submodule {
    options = {
      method = lib.mkOption {
        type = types.nullOr (types.strMatching "[A-Z]+");
        default = null;

        description = ''
          The method of the HTTPS requests that the rule covers. Null: all methods,
          and all connections to the destination that the proxy does not decrypt.
        '';
      };

      path = lib.mkOption {
        type = pathPattern;
        default = "/**";

        description = ''
          The paths of the requests that the rule covers: `*` is any text in one
          segment, `**` (a whole segment) is zero or more segments. Only with a
          method.
        '';
      };
    };
  };

  destination = types.submodule {
    options = {
      allow = lib.mkOption {
        type = types.listOf rule;
        default = [ ];
        description = "The requests that go through without a dialog.";
      };

      deny = lib.mkOption {
        type = types.listOf rule;
        default = [ ];
        description = "The requests that fail without a dialog. A deny rule wins over an allow rule.";
      };
    };
  };

  # The rules of each instance as agent-approve reads them (`ApprovalRule`).
  ruleLists = lib.mapAttrs (
    _: destinations:
    lib.concatLists (
      lib.mapAttrsToList (
        to: d:
        let
          of =
            answer:
            map (r: {
              inherit answer to;
              inherit (r) method;
              paths = r.path;
            });
        in
        of "Allow" d.allow ++ of "Deny" d.deny
      ) destinations
    )
  ) cfg.rules;

  errors = lib.concatLists (
    lib.mapAttrsToList (
      instance: destinations:
      let
        at = "programs.agent-sandbox.approvals.rules.${instance}";
      in
      lib.optional (
        !lib.elem instance instances
      ) "${at}: ${instance} is not an agent or profile (${lib.concatStringsSep ", " instances})."
      ++ lib.concatLists (
        lib.mapAttrsToList (
          to: d:
          lib.optional (
            builtins.match "[A-Za-z0-9.-]+:[0-9]+" to == null
          ) "${at}.\"${to}\": a destination is <host>:<port>."
          ++ map (_: "${at}.\"${to}\": a rule with a path must have a method.") (
            lib.filter (r: r.method == null && r.path != "/**") (d.allow ++ d.deny)
          )
        ) destinations
      )
    ) cfg.rules
  );

  # Path of an extra directory rule: `~/...` or `/...`.
  dirPath = types.strMatching "(~/|/)[^\"$`\\\\]*";

  dirRuleBucket = types.submodule {
    options = {
      readOnly = lib.mkOption {
        type = types.listOf dirPath;
        default = [ ];
        description = "Directories allowed read-only.";
      };

      readWrite = lib.mkOption {
        type = types.listOf dirPath;
        default = [ ];
        description = "Directories allowed read-write.";
      };

      deny = lib.mkOption {
        type = types.listOf dirPath;
        default = [ ];
        description = "Directories denied without showing a dialog.";
      };
    };
  };

  dirInstanceRules = types.submodule {
    options = {
      allProjects = lib.mkOption {
        type = dirRuleBucket;
        default = { };
        description = "Directory rules that apply to all projects.";
      };

      projects = lib.mkOption {
        type = types.attrsOf dirRuleBucket;
        default = { };
        description = "Directory rules scoped to one project root path.";
      };
    };
  };

  # Directory rules of each instance as agent-dir-approve and agent-sandbox read them (`DirRule`).
  dirRuleLists =
    let
      fromBucket =
        project: b:
        map (p: {
          answer = "Allow";
          access = "ReadOnly";
          path = p;
          inherit project;
        }) b.readOnly
        ++ map (p: {
          answer = "Allow";
          access = "ReadWrite";
          path = p;
          inherit project;
        }) b.readWrite
        ++ map (p: {
          answer = "Deny";
          access = null;
          path = p;
          inherit project;
        }) b.deny;
    in
    lib.mapAttrs (
      _: inst:
      fromBucket null inst.allProjects
      ++ lib.concatLists (lib.mapAttrsToList (proj: b: fromBucket proj b) inst.projects)
    ) cfg.dirs.rules;

  protectedDirPaths = [
    top.stateDir
    top.home
    top.profilesDir
    top.projectStore
    top.unsandboxedPrefix
  ]
  ++ map (p: "~/${p}") top.homeHidden;

  systemDirPrefixes = [
    "/etc"
    "/usr"
    "/bin"
    "/sbin"
    "/lib"
    "/lib64"
    "/nix"
    "/var"
    "/boot"
    "/dev"
    "/proc"
    "/sys"
    "/run"
    "/System"
    "/Library"
    "/Applications"
    "/private/etc"
    "/private/var"
  ];

  isBadDirPath =
    p:
    p == "/"
    || p == "~"
    || p == "~/"
    || lib.hasSuffix "/" p
    || lib.hasInfix "//" p
    || lib.elem ".." (lib.splitString "/" p);

  bucketErrors =
    at: b:
    let
      badPath =
        kind: p:
        lib.optional (isBadDirPath p) "${at}.${kind}: ${p} must be an absolute or ~/ path without '/', '~', '..', '//', or a trailing '/'.";

      hiddenCheck =
        kind: p:
        lib.optional (
          !isBadDirPath p && lib.any (prot: lib.hasPrefix "${prot}/" "${p}/") protectedDirPaths
        ) "${at}.${kind}: ${p} is inside a hidden or sandbox-internal directory.";

      rwCheck =
        p:
        lib.optional (
          !isBadDirPath p
          && lib.any (prot: lib.hasPrefix "${p}/" "${prot}/") (protectedDirPaths ++ top.readOnly)
        ) "${at}.readWrite: ${p} contains protected or default read-only paths."
        ++ lib.optional (
          !isBadDirPath p
          && lib.any (
            sys: lib.hasPrefix "${sys}/" "${p}/" || lib.hasPrefix "${p}/" "${sys}/"
          ) systemDirPrefixes
        ) "${at}.readWrite: ${p} overlaps a system directory.";
    in
    lib.concatMap (badPath "readOnly") b.readOnly
    ++ lib.concatMap (badPath "readWrite") b.readWrite
    ++ lib.concatMap (badPath "deny") b.deny
    ++ lib.concatMap (hiddenCheck "readOnly") b.readOnly
    ++ lib.concatMap (hiddenCheck "readWrite") b.readWrite
    ++ lib.concatMap rwCheck b.readWrite;

  dirErrors = lib.concatLists (
    lib.mapAttrsToList (
      instance: inst:
      let
        at = "programs.agent-sandbox.approvals.dirs.rules.${instance}";
      in
      lib.optional (
        !lib.elem instance instances
      ) "${at}: ${instance} is not an agent or profile (${lib.concatStringsSep ", " instances})."
      ++ bucketErrors "${at}.allProjects" inst.allProjects
      ++ lib.concatLists (
        lib.mapAttrsToList (
          proj: b:
          lib.optional (isBadDirPath proj) "${at}.projects.\"${proj}\": invalid project path."
          ++ bucketErrors "${at}.projects.\"${proj}\"" b
        ) inst.projects
      )
    ) cfg.dirs.rules
  );

  # The remote host of an ssh or scp rule: a host of `--ssh-linux`, `--ssh-macos` or
  # `--scp` (`SshDestination` in agentsandbox.lib), or `*` for all of them.
  sshHostPattern = "[*]|[A-Za-z0-9][A-Za-z0-9._@:-]*";

  # The command of an ssh rule: a name, not a path and not a wildcard
  # (`RemoteCommandName` in agentsandbox.lib).
  sshCommandPattern = "[A-Za-z0-9][A-Za-z0-9._-]*";

  # A word of an ssh rule: no control characters. The program gets each word as it is
  # (`RemoteSsh.commandLine`), thus a word can have spaces and quotes.
  sshWord = types.strMatching "[^[:cntrl:]]*";

  sshDestination = types.submodule {
    options = {
      allow = lib.mkOption {
        type = types.listOf (types.nonEmptyListOf sshWord);
        default = [ ];
        description = "The commands that run without a dialog.";
      };

      deny = lib.mkOption {
        type = types.listOf (types.nonEmptyListOf sshWord);
        default = [ ];
        description = "The commands that fail without a dialog. A deny rule wins over an allow rule.";
      };
    };
  };

  # The ssh rules of each instance as agent-host-command reads them (`SshRule`).
  sshRuleLists = lib.mapAttrs (
    _: hosts:
    lib.concatLists (
      lib.mapAttrsToList (
        host: d:
        map (pattern: {
          answer = "Allow";
          inherit host pattern;
        }) d.allow
        ++ map (pattern: {
          answer = "Deny";
          inherit host pattern;
        }) d.deny
      ) hosts
    )
  ) cfg.ssh.rules;

  sshErrors = lib.concatLists (
    lib.mapAttrsToList (
      instance: hosts:
      let
        at = "programs.agent-sandbox.approvals.ssh.rules.${instance}";
      in
      lib.optional (
        !lib.elem instance instances
      ) "${at}: ${instance} is not an agent or profile (${lib.concatStringsSep ", " instances})."
      ++ lib.concatLists (
        lib.mapAttrsToList (
          host: d:
          lib.optional (
            builtins.match sshHostPattern host == null
          ) "${at}.\"${host}\": a host is * or matches ${sshHostPattern}."
          ++ lib.concatMap (
            pattern:
            let
              shown = builtins.toJSON pattern;
            in
            lib.optional (builtins.match sshCommandPattern (lib.head pattern) == null)
              "${at}.\"${host}\": the first word of ${shown} is the command: a name that matches ${sshCommandPattern}, not * or **."
            ++ lib.optional (lib.elem "**" (lib.init pattern)) "${at}.\"${host}\": in ${shown}, ** comes only as the last word."
          ) (d.allow ++ d.deny)
        ) hosts
      )
    ) cfg.ssh.rules
  );

  # A copy that an scp rule covers (`ScpRule` in agentsandbox.lib).
  scpCopy = types.submodule {
    options = {
      direction = lib.mkOption {
        type = types.enum [
          "upload"
          "download"
        ];

        description = "`upload`: from the sandbox to the host. `download`: from the host to the sandbox.";
      };

      recursive = lib.mkOption {
        type = types.bool;
        default = false;
        description = "Whether the rule also covers a copy of a directory (`scp -r`).";
      };

      local = lib.mkOption {
        type = types.str;
        example = "/home/me/project/dist/**";
        description = "The paths in the sandbox: an absolute path or pattern.";
      };

      remote = lib.mkOption {
        type = types.str;
        example = "~/releases/*";
        description = "The paths on the host: `~`, `~/<path>` (in the home of your user there) or an absolute path or pattern.";
      };
    };
  };

  scpDestination = types.submodule {
    options = {
      allow = lib.mkOption {
        type = types.listOf scpCopy;
        default = [ ];
        description = "The copies that go through without a dialog.";
      };

      deny = lib.mkOption {
        type = types.listOf scpCopy;
        default = [ ];
        description = "The copies that fail without a dialog. A deny rule wins over an allow rule.";
      };
    };
  };

  # The scp rules of each instance as agent-host-command reads them (`ScpRule`).
  scpRuleLists = lib.mapAttrs (
    _: hosts:
    lib.concatLists (
      lib.mapAttrsToList (
        host: d:
        let
          rule = answer: c: {
            inherit answer host;
            inherit (c)
              direction
              recursive
              local
              remote
              ;
          };
        in
        map (rule "Allow") d.allow ++ map (rule "Deny") d.deny
      ) hosts
    )
  ) cfg.scp.rules;

  # Why `path` is not a path of an scp rule (`FilePattern` in agentsandbox.lib), or
  # nothing. `start` is the regular expression of its start.
  scpPathErrors =
    at: path: start:
    let
      parts = lib.tail (lib.splitString "/" path);
    in
    lib.optional (builtins.match start path == null) "${at}: ${path} does not match ${start}."
    ++ lib.optional (
      builtins.match ".*[[:cntrl:]].*" path != null
      || lib.any (c: lib.hasInfix c path) [
        "?"
        "["
        "]"
        "\\"
      ]
    ) "${at}: ${path} has a control character or a glob character other than * and **."
    ++ lib.optional (
      path != "/" && lib.any (p: p == "" || p == "." || p == "..") parts
    ) "${at}: ${path} has an empty, . or .. part."
    ++ lib.optional (lib.any (
      p: lib.hasInfix "**" p && p != "**"
    ) parts) "${at}: in ${path}, ** is a whole part (/a/**/b, not /a**).";

  scpErrors = lib.concatLists (
    lib.mapAttrsToList (
      instance: hosts:
      let
        at = "programs.agent-sandbox.approvals.scp.rules.${instance}";
      in
      lib.optional (
        !lib.elem instance instances
      ) "${at}: ${instance} is not an agent or profile (${lib.concatStringsSep ", " instances})."
      ++ lib.concatLists (
        lib.mapAttrsToList (
          host: d:
          lib.optional (
            builtins.match sshHostPattern host == null
          ) "${at}.\"${host}\": a host is * or matches ${sshHostPattern}."
          ++ lib.concatMap (
            c:
            scpPathErrors "${at}.\"${host}\"" c.local "/.*"
            ++ scpPathErrors "${at}.\"${host}\"" c.remote "~|~/.*|/.*"
          ) (d.allow ++ d.deny)
        ) hosts
      )
    ) cfg.scp.rules
  );

  # The dialog of the system. Its arguments: the seconds that it waits, the title and
  # the text.
  mkDialog =
    name: linuxScript: macosScript:
    if pkgs.stdenv.hostPlatform.isDarwin then
      pkgs.writeShellApplication {
        inherit name;
        runtimeInputs = [ pkgs.coreutils ];
        text = builtins.readFile macosScript;
      }
    else
      pkgs.writeShellApplication {
        inherit name;

        runtimeInputs = [
          pkgs.libnotify
          pkgs.coreutils
          pkgs.gnused
        ];

        text = builtins.readFile linuxScript;
      };

  dialog =
    mkDialog "agent-approval-dialog" ./outside/approval-dialog-linux.sh
      ./outside/approval-dialog-macos.sh;

  dirDialog =
    mkDialog "agent-dir-approval-dialog" ./outside/dir-approval-dialog-linux.sh
      ./outside/dir-approval-dialog-macos.sh;

  sshDialog =
    mkDialog "agent-ssh-approval-dialog" ./outside/ssh-approval-dialog-linux.sh
      ./outside/ssh-approval-dialog-macos.sh;

  # Asks for the paths that "Always allow" covers. Its arguments: the seconds that it
  # waits, the title, the text and the path to start with. It prints the pattern.
  pathEditor =
    if pkgs.stdenv.hostPlatform.isDarwin then
      pkgs.writeShellApplication {
        name = "agent-approval-paths";
        text = builtins.readFile ./outside/approval-paths-macos.sh;
      }
    else
      pkgs.writeShellApplication {
        name = "agent-approval-paths";

        runtimeInputs = [
          pkgs.zenity
          pkgs.coreutils
          pkgs.gnused
        ];

        text = builtins.readFile ./outside/approval-paths-linux.sh;
      };
in
{
  options.programs.agent-sandbox.approvals = {
    enable = lib.mkOption {
      type = types.bool;
      default = true;

      description = ''
        Whether a request to a domain that is not listed asks you, in a dialog, in place
        of HTTP status 403 from the proxy. For HTTPS, the proxy decrypts the request and
        the dialog shows its method and URL. You deny only this request, deny or allow
        its method on its domain for the rest of the session, or always deny or allow
        it (a rule of this agent and profile, see `saved`). Without an answer in
        `timeout` seconds, the proxy refuses it. An allowed request goes out without
        request rules: the agent can send data with it. Thus allow only a request that
        you know, and that the work needs. Not in the home mode: it sends data only to
        the agent's API.
      '';
    };

    timeout = lib.mkOption {
      type = types.ints.between 10 600;

      # Enough to read the dialog and to look at the domain. The agent waits for the
      # answer.
      default = 120;

      description = "How long the dialog waits for your answer, in seconds. Then the proxy refuses the request.";
    };

    rules = lib.mkOption {
      type = types.attrsOf (types.attrsOf destination);
      default = { };

      example = {
        claude-work."play.google.com:443" = {
          allow = [
            {
              method = "GET";
              path = "/log/**";
            }
          ];

          deny = [ { method = "POST"; } ];
        };
      };

      description = ''
        The rules of the dialog, for each agent and profile (`claude`, `claude-work`),
        then for each destination (`<host>:<port>`). A request that a
        rule covers does not ask. A deny rule wins over an allow rule. The rules have
        the same form as the lines in `saved`, and `agent-approvals` prints those as
        Nix for this option. A domain here stays not listed: its other requests ask.
      '';
    };

    saved = lib.mkOption {
      type = homePaths.type;
      readOnly = true;
      default = "${top.stateDir}/approval-rules";

      description = ''
        The directory with the rules that your answers "Always deny" and "Always
        allow" add, outside the sandbox, on this machine only. One file for each agent
        and profile (`claude-work`), one rule on each line, as `rules`:
        `allow example.com:443 GET /v1/**` (the GET requests to the paths of the
        pattern), `deny example.com:443 POST` (all POST requests), or
        `deny example.com:8443` (all requests and connections). To forget an answer,
        remove its line. Then the dialog asks again, in the next session.
      '';
    };

    ruleLists = lib.mkOption {
      type = types.attrsOf (types.listOf types.attrs);
      internal = true;
      readOnly = true;
      default = ruleLists;
      description = "The rules of each agent and profile, as agent-approve reads them (`Config.rules`).";
    };

    command = lib.mkOption {
      type = types.nullOr types.package;
      internal = true;
      readOnly = true;

      default =
        if cfg.enable || cfg.dirs.enable || cfg.ssh.enable then
          scriptsCommand {
            name = "agent-approvals";

            settings = {
              readOnlyDirs = top.readOnly;
              remoteRules = top.remoteSystemCommands;

              instances = map (
                name:
                let
                  agent = top.agentInstances.${name}.agent;
                  agentDomains = access.merge [
                    top.domains
                    top.agents.${agent}.domains
                  ];
                in
                {
                  inherit name;
                  rules = ruleLists.${name} or [ ];
                  domains = access.requests top.tunnels agentDomains;
                  saved = "${cfg.saved}/${name}";
                  dirRules = dirRuleLists.${name} or [ ];
                  dirSaved = "${cfg.dirs.saved}/${name}";
                  sshRules = sshRuleLists.${name} or [ ];
                  sshSaved = "${cfg.ssh.saved}/${name}";
                }
              ) instances;
            };
          }
        else
          null;

      description = "`agent-approvals`, which shows saved rules as Nix and removes rules superseded by Nix settings.";
    };

    dirs = {
      enable = lib.mkOption {
        type = types.bool;
        default = cfg.enable;
        defaultText = lib.literalExpression "config.programs.agent-sandbox.approvals.enable";

        description = ''
          Whether `agent-request-dir` inside the sandbox can ask you to grant
          read-only or read-write access to directories outside the project. Approved
          grants take effect on the next session start.
        '';
      };

      rules = lib.mkOption {
        type = types.attrsOf dirInstanceRules;
        default = { };

        description = ''
          Directory access rules for each agent and profile (`claude`, `claude-work`),
          scoped to `allProjects` or one project in `projects`.
        '';
      };

      saved = lib.mkOption {
        type = homePaths.type;
        readOnly = true;
        default = "${top.stateDir}/dir-rules";

        description = ''
          The directory with permanent directory rules saved by dialog answers, outside
          the sandbox, one JSONL file per agent and profile.
        '';
      };

      once = lib.mkOption {
        type = homePaths.type;
        readOnly = true;
        default = "${top.stateDir}/dir-once";

        description = ''
          The directory with one-shot directory grants (`Allow next session`), one file
          per agent, profile, and project, consumed on the next session start.
        '';
      };

      ruleLists = lib.mkOption {
        type = types.attrsOf (types.listOf types.attrs);
        internal = true;
        readOnly = true;
        default = dirRuleLists;
        description = "The directory rules of each agent and profile (`DirRule`).";
      };

      dialog = lib.mkOption {
        type = types.package;
        internal = true;
        default = dirDialog;

        description = ''
          The program that asks the user about directory access (`dialog` in
          agent-dir-approve): on Linux a notification with buttons (notify-send), on
          macOS a dialog (osascript).
        '';
      };
    };

    ssh = {
      enable = lib.mkOption {
        type = types.bool;
        default = cfg.enable;
        defaultText = lib.literalExpression "config.programs.agent-sandbox.approvals.enable";

        description = ''
          Whether `ssh <host> <command>` on a host of `--ssh-linux` or
          `--ssh-macos` asks you in a dialog when the command is not a read-only
          command of `remoteSystemCommands` and no rule covers it. Without it, such a
          command fails. You deny or allow only this command, deny or allow it for the
          rest of the session, or always deny or allow it (a rule of this agent and
          profile, see `saved`). "Always allow" asks for the pattern that the rule
          covers. An allowed command runs as you on the host, and it can change the
          host. Thus allow only a command that you know. The same dialog asks about
          each copy with scp (`approvals.scp`). Without it, only a copy that a rule
          allows goes through.
        '';
      };

      rules = lib.mkOption {
        type = types.attrsOf (types.attrsOf sshDestination);
        default = { };

        example = {
          claude-work."*".allow = [
            [
              "docker"
              "logs"
              "--tail"
              "*"
              "*"
            ]
          ];

          claude-work."web.example.com".deny = [
            [
              "sudo"
              "**"
            ]
          ];
        };

        description = ''
          The rules of the ssh dialog, for each agent and profile (`claude`,
          `claude-work`), then for each host as the flag gives it, or `*` for all hosts.
          A rule is a list of words: the command, then its arguments. The command is a
          name, not a wildcard. `*` is any one argument, and `**` (only as the last
          word) is zero or more arguments. A command that a rule covers does not ask. A
          deny rule wins over an allow rule, also over the read-only commands. The rules
          have the same form as the lines in `saved`, and `agent-approvals` prints those
          as Nix for this option.
        '';
      };

      saved = lib.mkOption {
        type = homePaths.type;
        readOnly = true;
        default = "${top.stateDir}/ssh-approval-rules";

        description = ''
          The directory with the rules that your answers "Always deny" and "Always
          allow" of the ssh dialog add, outside the sandbox, on this machine only. One
          file for each agent and profile, one rule on each line, as JSON. To forget an
          answer, remove its line.
        '';
      };

      ruleLists = lib.mkOption {
        type = types.attrsOf (types.listOf types.attrs);
        internal = true;
        readOnly = true;
        default = sshRuleLists;
        description = "The ssh rules of each agent and profile, as agent-host-command reads them (`SshRule`).";
      };

      dialog = lib.mkOption {
        type = types.package;
        internal = true;
        default = sshDialog;

        description = ''
          The program that asks the user about a command on a remote host
          (`SshDialog` in agent-host-command): on Linux a notification with buttons
          (notify-send), on macOS a dialog (osascript). Its arguments: the seconds that
          it waits, the title and the text. It prints `deny`, `deny-session`,
          `deny-always`, `allow-once`, `allow-session` or `allow-always`. The tests give
          a program that answers without a person.
        '';
      };
    };

    scp = {
      rules = lib.mkOption {
        type = types.attrsOf (types.attrsOf scpDestination);
        default = { };

        example = {
          claude-work."web.example.com".allow = [
            {
              direction = "download";
              local = "/home/me/project/**";
              remote = "/var/log/nginx/*";
            }
          ];
        };

        description = ''
          The rules of the copies with scp, for each agent and profile (`claude`,
          `claude-work`), then for each host as the flag gives it, or `*` for all hosts.
          A rule has the direction, whether it also covers `scp -r`, the local path and
          the remote path. In a part of a path, `*` is any text, and `**` (a whole part)
          is zero or more parts. A copy that a rule covers does not ask. A deny rule wins
          over an allow rule. A copy that no rule covers asks in the dialog of
          `approvals.ssh` (never without a rule or your answer). The rules have the same
          form as the lines in `saved`.
        '';
      };

      saved = lib.mkOption {
        type = homePaths.type;
        readOnly = true;
        default = "${top.stateDir}/scp-approval-rules";

        description = ''
          The directory with the rules that your answers "Always deny" and "Always
          allow" for scp add, outside the sandbox, on this machine only. One file for
          each agent and profile, one rule on each line, as JSON. To forget an answer,
          remove its line.
        '';
      };

      ruleLists = lib.mkOption {
        type = types.attrsOf (types.listOf types.attrs);
        internal = true;
        readOnly = true;
        default = scpRuleLists;
        description = "The scp rules of each agent and profile, as agent-host-command reads them (`ScpRule`).";
      };
    };

    pathEditor = lib.mkOption {
      type = types.package;
      internal = true;
      default = pathEditor;

      description = ''
        The program that asks for the pattern that "Always allow" covers: the paths of
        an HTTPS request (`pathEditor` in agent-approve), or the host and the words of
        a command on a remote host (agent-host-command). On Linux a window with a text
        field (zenity), on macOS a dialog (osascript). Its arguments: the seconds that
        it waits, the title, the text and the text to start with. It prints the
        pattern. The tests give a program that answers without a person.
      '';
    };

    dialog = lib.mkOption {
      type = types.package;
      internal = true;
      default = dialog;

      description = ''
        The program that asks the user (`dialog` in agent-approve): on Linux a
        notification with buttons (notify-send), on macOS a dialog (osascript). Its
        arguments: the seconds that it waits, the title and the text. It prints
        `deny`, `deny-session`, `deny-always`, `allow-session` or `allow-always`. The
        tests give a program that answers without a person.
      '';
    };
  };

  config.programs.agent-sandbox = {
    # Default approval rules per agent (`agentApprovalRules` in sandbox-settings.nix),
    # applied to every enabled instance of that agent. Each rule list uses `mkDefault`
    # so user settings in `approvals.rules` can override it.
    approvals.rules = lib.filterAttrs (_: rules: rules != { }) (
      lib.mapAttrs (
        _: instance:
        lib.mapAttrs (_: lib.mapAttrs (_: lib.mkDefault)) (
          sandboxSettings.agentApprovalRules.${instance.agent} or { }
        )
      ) top.agentInstances
    );

    assertions = map (message: {
      assertion = false;
      inherit message;
    }) (errors ++ dirErrors ++ sshErrors ++ scpErrors);
  };
}
