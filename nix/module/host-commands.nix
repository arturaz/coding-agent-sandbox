# The commands that an agent in the sandbox runs outside it (agent-host-command,
# agent-sandbox/scala/mains/AgentHostCommand.scala), and their rules
# (`programs.agent-sandbox.systemCommands`). A mode with `system` (modes.nix) gets
# them. Each only shows the system: on Linux, the sandbox's own PID and network
# namespaces hide the user's processes and the host's network, and the sandbox has no
# D-Bus. On macOS, Seatbelt lets the agent see only its own processes. Linux and macOS
# have different commands (`linuxRules`, `darwinRules`). Review this file to see what
# such an agent can do outside the sandbox.
#
# Each command runs as the user, without sudo. Thus each rule uses allowlists: only the
# listed verbs, options and value options can run. This blocks what the user can do
# without root: start, stop or suspend through systemd and polkit (or launchd), read or
# write a file (an option that names a file), show the environment of the user's
# processes, or connect to another machine. A rule refuses positional arguments when
# `positional` is false (ps, log, free, uptime).
#
# With `programs.agent-sandbox.allowSuspend`, every sandbox also gets `systemctl suspend`
# on Linux or `pmset sleepnow` on macOS (`programs.agent-sandbox.withSuspend`). A mode with `ssh` hosts (modes.nix) gets
# `ssh <host> <command>` (`programs.agent-sandbox.sshCommands`): this command changes
# the host, thus such a mode has a higher danger. A session with the flags
# `--ssh-ro-linux <host>` or `--ssh-ro-macos <host>` gets `ssh <host> <command>` with
# only the commands of `linuxRules` or `darwinRules` without a question
# (`programs.agent-sandbox.remoteSystemCommands`). See docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) types;
  inherit (pkgs.stdenv.hostPlatform) isDarwin;

  # The system's systemd: its systemctl and journalctl match the running systemd. Each
  # Linux system keeps them in another directory (NixOS, then the others).
  # agent-host-command runs the first that exists. Not from PATH: the user can change
  # it.
  systemdPrograms =
    name:
    map (dir: "${dir}/${name}") [
      "/run/current-system/sw/bin"
      "/usr/bin"
      "/bin"
    ];

  optionName = types.strMatching "--?[A-Za-z0-9][A-Za-z0-9-]*";

  # The rule of a command's arguments, without the program: a command of a remote
  # host (`remoteSystemCommands`) has no local program.
  argOptions = {
    fixedArgs = lib.mkOption {
      type = types.listOf types.str;
      default = [ ];
      description = "The arguments before the agent's.";
    };

    verbs = lib.mkOption {
      type = types.nullOr (types.listOf (types.strMatching "[a-z][a-z0-9-]*"));
      default = null;

      description = ''
        When set, the agent's first argument must be one of these. Then `positional`
        does not apply to that argument.
      '';
    };

    options = lib.mkOption {
      type = types.listOf optionName;
      default = [ ];

      description = ''
        The options without a value that the agent can give, by their exact form
        (`--user`, `-a`, `-br`). No getopt prefix abbreviations.
      '';
    };

    valueOptions = lib.mkOption {
      type = types.listOf optionName;
      default = [ ];

      description = ''
        The options with a value that the agent can give, by their exact form
        (`--output`, `-o`). With `=value` or an attached short-option value (`-n50`),
        the value stays in the same word. Otherwise, the next argument is the value
        only when it does not start with `-`.
      '';
    };

    positional = lib.mkOption {
      type = types.bool;
      default = true;
      description = "Whether the agent can give arguments that are not options.";
    };

    endOfOptions = lib.mkOption {
      type = types.bool;
      default = false;

      description = ''
        Whether `--` comes after the verb (before all of the agent's arguments,
        without `verbs`). Then the program does not read the agent's other arguments
        as options.
      '';
    };

    allowOptionsOnly = lib.mkOption {
      type = types.bool;
      default = false;

      description = ''
        When `verbs` is set, also allow calls with no verb when every argument is an
        allowed option (no positional arguments, e.g. `systemctl --failed`).
      '';
    };
  };

  argRule = types.submodule { options = argOptions; };

  rule = types.submodule {
    options = argOptions // {
      program = lib.mkOption {
        type = types.coercedTo (types.strMatching "/.+") lib.singleton (
          types.nonEmptyListOf (types.strMatching "/.+")
        );

        description = ''
          The program that runs outside the sandbox. A list: the first of these paths
          that exists.
        '';
      };
    };
  };

  # systemctl without its program, verbs or options: the parts that every rule of it
  # shares, also on a remote host.
  systemctlArgs.fixedArgs = [
    "--no-pager"
    "--no-ask-password"
  ];

  # systemctl on this machine, without its verbs or options.
  systemctl = systemctlArgs // {
    program = systemdPrograms "systemctl";
  };

  # pmset on macOS: only `sleepnow`, with `programs.agent-sandbox.allowSuspend`.
  pmset = {
    program = "/usr/bin/pmset";
    verbs = [ "sleepnow" ];
    positional = false;
  };

  # The ssh settings of a mode's `ssh` hosts (modes.nix), by the name that the agent
  # types. ssh uses the first value that it finds, thus `Host *` comes last. The
  # types of the hosts' options (modes.nix) keep spaces and quotes out of this file.
  sshConfig =
    hosts:
    pkgs.writeText "agent-ssh-config" (
      lib.concatStrings (
        lib.mapAttrsToList (name: h: ''
          Host ${name}
            HostName ${h.host}
            User ${h.user}
            Port ${toString h.port}
            IdentityFile ${h.key}
        '') hosts
      )
      + ''
        Host *
          # Only the key of the host. Not the user's ssh agent or other keys.
          IdentitiesOnly yes
          IdentityAgent none
          PreferredAuthentications publickey

          # No question: no password, and only a host key that the user's
          # known_hosts has. ssh does not add a key to it.
          BatchMode yes
          StrictHostKeyChecking yes
          UpdateHostKeys no

          # No way from the host back to this machine, and no command here.
          ForwardAgent no
          ForwardX11 no
          ClearAllForwardings yes
          Tunnel no
          PermitLocalCommand no
          ProxyCommand none
          ProxyJump none

          # Not a connection that the user's own ssh opened.
          ControlMaster no
          ControlPath none
          RequestTTY no
      ''
    );

  # The commands of Linux: systemd, procps, iproute2 and util-linux.
  linuxRules = {
    systemctl = systemctlArgs // {
      # Only the verbs that show. Not `start`, `stop`, `reboot`, ...: polkit lets the
      # user of the active session do some of them without a password. Not
      # `show-environment`: with `--user`, it can show session tokens. `suspend` only
      # with `programs.agent-sandbox.allowSuspend`.
      verbs = [
        "status"
        "show"
        "cat"
        "list-units"
        "list-unit-files"
        "list-timers"
        "list-sockets"
        "list-paths"
        "list-automounts"
        "list-jobs"
        "list-dependencies"
        "is-active"
        "is-enabled"
        "is-failed"
        "is-system-running"
        "get-default"
      ];

      # `systemctl --failed` (and other options-only calls) defaults to `list-units`.
      allowOptionsOnly = true;

      # Only read-only display and filter options. Not `--host`/`-H`, `--machine`/`-M`,
      # `--root`, `--image`, `--capsule`, `--when`, `--ignore-inhibitors`,
      # `--check-inhibitors` or `--force`. `--no-pager` and `--no-ask-password` are
      # already in `fixedArgs`, and agents often pass them too.
      options = [
        "--no-pager"
        "--no-ask-password"
        "--user"
        "--system"
        "-a"
        "--all"
        "-l"
        "--full"
        "-q"
        "--quiet"
        "--no-legend"
        "--failed"
        "--plain"
        "--value"
        "--reverse"
        "--before"
        "--after"
        "--with-dependencies"
        "--show-types"
        "-r"
        "--recursive"
      ];

      valueOptions = [
        "-t"
        "--type"
        "--state"
        "-p"
        "--property"
        "-n"
        "--lines"
        "-o"
        "--output"
        "--json"
      ];
    };

    journalctl = {
      fixedArgs = [ "--no-pager" ];

      # Only read-only query and format options. Not options that write (`--cursor-file`,
      # `--vacuum-*`, `--rotate`, `--flush`, `--sync`) or read arbitrary paths
      # (`--file`, `--directory`, `--root`, `--image`, `--machine`). `--no-pager` is
      # already in `fixedArgs`, and agents often pass it too.
      options = [
        "--no-pager"
        "--user"
        "--system"
        "-k"
        "--dmesg"
        "--list-boots"
        "-e"
        "--pager-end"
        "-r"
        "--reverse"
        "-x"
        "--catalog"
        "-q"
        "--quiet"
        "-a"
        "--all"
        "-l"
        "--full"
        "--no-full"
        "--no-hostname"
        "--utc"
        "-N"
        "--fields"
        "--disk-usage"
        "-f"
        "--follow"
      ];

      valueOptions = [
        "-u"
        "--unit"
        "--user-unit"
        "-t"
        "--identifier"
        "-p"
        "--priority"
        "-g"
        "--grep"
        "--case-sensitive"
        "-b"
        "--boot"
        "-n"
        "--lines"
        "-o"
        "--output"
        "--output-fields"
        "-S"
        "--since"
        "-U"
        "--until"
        "--facility"
        "-F"
        "--field"
        "--invocation"
      ];
    };

    # Only the listed UNIX and GNU options (with a dash): a word without a dash is a BSD
    # option, and the BSD option `e` shows the environment of the processes, which can
    # have tokens.
    ps = {
      positional = false;

      options = [
        "-e"
        "-A"
        "-a"
        "-d"
        "-N"
        "-f"
        "-F"
        "-l"
        "-H"
        "-w"
        "-L"
        "-T"
        "-m"
        "-y"
        "--forest"
        "--no-headers"
        "--headers"
        "--cumulative"
        "--deselect"
        "--wide"
      ];

      valueOptions = [
        "-o"
        "-O"
        "-p"
        "-q"
        "-u"
        "-U"
        "-g"
        "-G"
        "-C"
        "-t"
        "-s"
        "--format"
        "--sort"
        "--pid"
        "--ppid"
        "--quick-pid"
        "--user"
        "--User"
        "--group"
        "--Group"
        "--sid"
        "--tty"
        "--cols"
        "--columns"
        "--rows"
        "--lines"
      ];
    };

    # The changes need root. Only display and family options: not `-b`/`-batch`, which
    # reads commands from a file and shows its lines in errors.
    ip = {

      options = [
        "-4"
        "-6"
        "-0"
        "-j"
        "-json"
        "--json"
        "-p"
        "-pretty"
        "--pretty"
        "-s"
        "-stats"
        "-statistics"
        "--stats"
        "--statistics"
        "-d"
        "-details"
        "--details"
        "-o"
        "-oneline"
        "--oneline"
        "-r"
        "-resolve"
        "--resolve"
        "-br"
        "-brief"
        "--brief"
        "-h"
        "-human"
        "-human-readable"
        "--human"
        "--human-readable"
        "-iec"
        "--iec"
        "-V"
        "-Version"
        "--Version"
      ];

      valueOptions = [
        "-f"
        "-family"
        "--family"
        "-c"
        "-color"
        "--color"
      ];
    };

    # Only display and protocol options: not `--filter`/`-F` (reads a file),
    # `--diag`/`-D` (writes a file) or `--kill`/`-K` (closes sockets).
    ss = {

      options = [
        "-n"
        "--numeric"
        "-r"
        "--resolve"
        "-a"
        "--all"
        "-l"
        "--listening"
        "-o"
        "--options"
        "-e"
        "--extended"
        "-m"
        "--memory"
        "-p"
        "--processes"
        "-T"
        "--threads"
        "-i"
        "--info"
        "-s"
        "--summary"
        "-4"
        "--ipv4"
        "-6"
        "--ipv6"
        "-0"
        "--packet"
        "-t"
        "--tcp"
        "-u"
        "--udp"
        "-d"
        "--dccp"
        "-w"
        "--raw"
        "-x"
        "--unix"
        "-S"
        "--sctp"
        "-H"
        "--no-header"
        "-O"
        "--oneline"
      ];
    };

    df = {

      options = [
        "-a"
        "--all"
        "-h"
        "--human-readable"
        "-H"
        "--si"
        "-i"
        "--inodes"
        "-k"
        "-l"
        "--local"
        "-P"
        "--portability"
        "-T"
        "--print-type"
        "--total"
      ];

      valueOptions = [
        "-B"
        "--block-size"
        "-t"
        "--type"
        "-x"
        "--exclude-type"
        "--output"
      ];
    };

    # Only query and format options: not `--tab-file`/`-F`, which reads a file.
    findmnt = {

      options = [
        "-a"
        "--ascii"
        "-A"
        "--all"
        "-b"
        "--bytes"
        "-c"
        "--canonicalize"
        "-D"
        "--df"
        "-e"
        "--evaluate"
        "-f"
        "--first-only"
        "-i"
        "--invert"
        "-J"
        "--json"
        "-k"
        "--kernel"
        "-l"
        "--list"
        "-m"
        "--mtab"
        "-n"
        "--noheadings"
        "-P"
        "--pairs"
        "-r"
        "--raw"
        "-R"
        "--submounts"
        "-s"
        "--fstab"
        "-u"
        "--notruncate"
        "--output-all"
        "--tree"
        "--real"
        "--pseudo"
      ];

      valueOptions = [
        "-d"
        "--direction"
        "-o"
        "--output"
        "-S"
        "--source"
        "-T"
        "--target"
        "-t"
        "--types"
      ];
    };

    lsblk = {

      options = [
        "-a"
        "--all"
        "-b"
        "--bytes"
        "-d"
        "--nodeps"
        "-D"
        "--discard"
        "-f"
        "--fs"
        "-i"
        "--ascii"
        "-J"
        "--json"
        "-l"
        "--list"
        "-m"
        "--perms"
        "-M"
        "--merge"
        "-n"
        "--noheadings"
        "-O"
        "--output-all"
        "-p"
        "--paths"
        "-P"
        "--pairs"
        "-r"
        "--raw"
        "-S"
        "--scsi"
        "-s"
        "--inverse"
        "-t"
        "--topology"
        "-z"
        "--zoned"
      ];

      valueOptions = [
        "-e"
        "--exclude"
        "-I"
        "--include"
        "-o"
        "--output"
        "-T"
        "--tree"
        "-x"
        "--sort"
      ];
    };

    free = {
      positional = false;

      options = [
        "-b"
        "--bytes"
        "-k"
        "--kibi"
        "-m"
        "--mebi"
        "-g"
        "--gibi"
        "--tebi"
        "--pebi"
        "--kilo"
        "--mega"
        "--giga"
        "--tera"
        "--peta"
        "-h"
        "--human"
        "--si"
        "-l"
        "--lohi"
        "-t"
        "--total"
        "-w"
        "--wide"
        "-v"
        "--committed"
        "-L"
        "--line"
      ];
    };

    uptime = {
      positional = false;

      options = [
        "-p"
        "--pretty"
        "-s"
        "--since"
        "-r"
        "--raw"
        "-c"
        "--container"
        "-V"
        "--version"
      ];
    };
  };

  # The programs of `linuxRules` on this machine. systemctl's is in `systemctl`.
  linuxPrograms = {
    journalctl = systemdPrograms "journalctl";
    ps = lib.getExe' pkgs.procps "ps";
    ip = lib.getExe' pkgs.iproute2 "ip";
    ss = lib.getExe' pkgs.iproute2 "ss";
    df = lib.getExe' pkgs.coreutils "df";
    findmnt = lib.getExe' pkgs.util-linux "findmnt";
    lsblk = lib.getExe' pkgs.util-linux "lsblk";
    free = lib.getExe' pkgs.procps "free";
    uptime = lib.getExe' pkgs.procps "uptime";
  };

  # The commands of macOS: the system's own programs, because they match the running
  # system (launchd, the unified log) and nixpkgs does not have most of them.
  darwinRules = {
    # Only the verbs that show. Not `bootstrap`, `kickstart`, `kill`, `enable`, ...: the
    # user can start and stop the services of the gui domain without a password.
    launchctl = {

      verbs = [
        "print"
        "print-cache"
        "print-disabled"
        "list"
        "blame"
        "error"
        "version"
        "variant"
        "managerpid"
        "manageruid"
        "managername"
      ];
    };

    # The unified log. Not `collect` (it writes a file), `config` or `erase`. Only the
    # listed options: a word without a dash, `--archive` and `--file` name a log
    # archive.
    log = {

      verbs = [
        "show"
        "stream"
        "stats"
      ];

      positional = false;

      options = [
        "--info"
        "--debug"
        "--signpost"
        "--backtrace"
        "--source"
        "--loss"
        "--no-info"
        "--no-debug"
        "--no-signpost"
        "--no-backtrace"
        "--no-source"
        "--no-loss"
      ];

      valueOptions = [
        "--predicate"
        "--last"
        "--start"
        "--end"
        "--style"
        "--color"
        "--timezone"
        "--process"
        "--level"
        "--type"
        "--sender"
        "--sort"
        "--count"
      ];
    };

    # Only the listed options (with a dash), and not `-e` or `-E`: both show the
    # environment of the processes, which can have tokens. macOS's ps also reads a word
    # without a dash as options (`ps aux`), thus `positional` is false.
    ps = {
      positional = false;

      options = [
        "-a"
        "-A"
        "-c"
        "-d"
        "-f"
        "-h"
        "-j"
        "-l"
        "-L"
        "-M"
        "-m"
        "-r"
        "-S"
        "-T"
        "-v"
        "-w"
        "-x"
        "-X"
      ];

      valueOptions = [
        "-o"
        "-O"
        "-p"
        "-t"
        "-u"
        "-U"
        "-g"
        "-G"
      ];
    };

    # The open files and the sockets of the user's processes (`lsof -iTCP
    # -sTCP:LISTEN`), as ss on Linux.
    lsof = {

      options = [
        "-n"
        "-P"
        "-l"
        "-t"
        "-a"
        "-w"
      ];

      valueOptions = [
        "-i"
        "-s"
        "-p"
        "-u"
        "-c"
        "-d"
        "-F"
      ];
    };

    # The changes need root.
    ifconfig = {

      options = [
        "-a"
        "-l"
        "-u"
        "-d"
        "-v"
        "-L"
        "-m"
      ];
    };

    netstat = {

      options = [
        "-a"
        "-n"
        "-r"
        "-i"
        "-b"
        "-l"
        "-s"
        "-v"
        "-W"
        "-L"
        "-m"
      ];

      valueOptions = [
        "-f"
        "-p"
        "-I"
      ];
    };

    df = {

      options = [
        "-a"
        "-b"
        "-g"
        "-H"
        "-h"
        "-i"
        "-k"
        "-l"
        "-m"
        "-n"
        "-P"
        "-Y"
      ];

      valueOptions = [ "-T" ];
    };

    # Only the verbs that show. The others change disks, and the user can do some of
    # them without a password (`unmount`, `eject`).
    diskutil = {

      verbs = [
        "list"
        "info"
      ];

      options = [
        "-plist"
        "-all"
      ];
    };

    vm_stat = {
      positional = false;
      options = [ "-a" ];
    };

    uptime = {
      positional = false;
    };

    sw_vers = {
      positional = false;

      options = [
        "-productName"
        "-productVersion"
        "-productVersionExtra"
        "-buildVersion"
      ];
    };
  };
  # The programs of `darwinRules` on this machine.
  darwinPrograms = {
    launchctl = "/bin/launchctl";
    log = "/usr/bin/log";
    ps = "/bin/ps";
    lsof = "/usr/sbin/lsof";
    ifconfig = "/sbin/ifconfig";
    netstat = "/usr/sbin/netstat";
    df = "/bin/df";
    diskutil = "/usr/sbin/diskutil";
    vm_stat = "/usr/bin/vm_stat";
    uptime = "/usr/bin/uptime";
    sw_vers = "/usr/bin/sw_vers";
  };

  # The rules of `rules` (an attrset by name), each with its program in `programs`.
  withPrograms = programs: rules: lib.mapAttrs (name: r: r // { program = programs.${name}; }) rules;

  linux = withPrograms (linuxPrograms // { systemctl = systemctl.program; }) linuxRules;
  darwin = withPrograms darwinPrograms darwinRules;
in
{
  options.programs.agent-sandbox.allowSuspend = lib.mkOption {
    type = types.bool;
    default = false;

    description = ''
      Whether an agent in the sandbox can suspend the machine (`systemctl suspend` on
      Linux or `pmset sleepnow` on macOS, run outside the sandbox by
      agent-host-command). Then you can give it work, and tell it to suspend the machine
      at the end.
    '';
  };

  options.programs.agent-sandbox.withSuspend = lib.mkOption {
    type = types.functionTo (types.attrsOf rule);
    internal = true;
    readOnly = true;

    description = ''
      The commands of a sandbox (by name) with `systemctl suspend` (Linux) or `pmset
      sleepnow` (macOS) too, if `programs.agent-sandbox.allowSuspend`.
    '';

    default =
      commands:
      if !config.programs.agent-sandbox.allowSuspend then
        commands
      else if isDarwin then
        commands // { inherit pmset; }
      else
        commands
        // {
          systemctl =
            if commands ? systemctl then
              commands.systemctl
              // {
                verbs = commands.systemctl.verbs ++ [ "suspend" ];
              }
            else
              systemctl
              // {
                verbs = [ "suspend" ];
                positional = false;
              };
        };
  };

  options.programs.agent-sandbox.sshCommands = lib.mkOption {
    type = types.functionTo (types.attrsOf rule);
    internal = true;
    readOnly = true;

    description = ''
      The commands of a mode with `ssh` (modes.nix), from its hosts: `ssh <host>
      <command>`. Nothing for a mode without hosts.
    '';

    default =
      hosts:
      lib.optionalAttrs (hosts != { }) {
        ssh = {
          program = lib.getExe pkgs.openssh;

          # `-F`: only this file, not the user's ssh settings (its hosts, its
          # ProxyCommand, its agent). `-n`: no input.
          fixedArgs = [
            "-F"
            "${sshConfig hosts}"
            "-n"
          ];

          verbs = lib.attrNames hosts;

          # ssh reads options also after the host. `-o ProxyCommand=...` would run a
          # command outside the sandbox. After `--`, the agent's arguments are only the
          # command on the host.
          endOfOptions = true;
        };
      };
  };

  options.programs.agent-sandbox.systemCommands = lib.mkOption {
    type = types.attrsOf rule;
    internal = true;
    readOnly = true;
    description = "The commands of a mode with `system` (or the flag `--system`), by the name that the agent types.";
    default = if isDarwin then darwin else linux;
  };

  options.programs.agent-sandbox.remoteSystemCommands = lib.mkOption {
    type = types.submodule {
      options = {
        linux = lib.mkOption { type = types.attrsOf argRule; };
        darwin = lib.mkOption { type = types.attrsOf argRule; };
      };
    };

    internal = true;
    readOnly = true;

    description = ''
      The commands that `ssh <host> <command>` runs without a question on a host of
      the flags `--ssh-ro-linux` (`linux`) and `--ssh-ro-macos` (`darwin`), by name:
      the rules of `systemCommands` without their programs. The host finds the
      program on its own PATH. Both are on each system: the machine of the agent and
      the host can have different systems.
    '';

    # Never merge the two: the same option shows other data on the other system
    # (`ps -e` shows the environment of the processes on macOS).
    default = {
      linux = linuxRules;
      darwin = darwinRules;
    };
  };
}
