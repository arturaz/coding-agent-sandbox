# The modes of the agents (`programs.agent-sandbox.modes`). `<agent>` starts the mode
# `sandbox`, and `<agent>-mode <mode>` (agent-mode) starts the others. A mode is a set
# of capabilities: the files (`files`), the network (`network`, `domains`), the
# commands that show the system (`system`), ssh to some hosts (`ssh`), and the Nix
# daemon (`nix`). The flags of `<agent>-mode` (`programs.agent-sandbox.flags`: by
# default `--nix`, `--offline`, `--open`, `--read-only`, `--system`) change one option
# of any mode that takes them (`modeFlags`). This file sets the default modes, the
# default flags, and the rules between the options. sandbox.nix makes one command for each mode, with the parts of its
# settings for the values that the flags give. The sandbox merges them when it starts.
# agent-mode calculates the danger of a variant from its capabilities. The mode `unsandboxed` is
# not here: it has no sandbox (`allowUnsandboxed`, sandbox.nix). See
# docs/agent-sandbox.md.
{
  config,
  lib,
  ...
}:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };

  # A name that a person types: a mode (`<agent>-mode <name>`, also in the name of its
  # command), or a host of `ssh` (`ssh <name>`, the verb of host-commands.nix).
  namePattern = "[a-z][a-z0-9-]*";
  isName = name: builtins.match namePattern name != null;

  sshHost = types.submodule {
    options = {
      host = lib.mkOption {
        type = types.strMatching "[A-Za-z0-9][A-Za-z0-9.:-]*";
        description = "The address of the host: a DNS name, or an IPv4 or IPv6 address.";
      };

      user = lib.mkOption {
        type = types.strMatching "[a-z_][a-z0-9_.-]*";
        description = "The user on the host.";
      };

      port = lib.mkOption {
        type = types.port;
        default = 22;
        description = "The port of the host's ssh server.";
      };

      key = lib.mkOption {
        type = homePaths.type;

        description = ''
          The private key for this host (`~/<path>`), without a passphrase. Make a new
          key for each mode and host, not your own key. On the host, give it only
          what the agent needs (`restrict`, `command=` in `authorized_keys`). ssh runs
          outside the sandbox, thus the agent cannot read the key. It must be in a path
          of `homeHidden`, thus the home mode cannot read it either.
        '';
      };
    };
  };

  # The values of the options of a mode that a flag can set (`programs.agent-sandbox.flags`).
  # A flag does not give or take `files = "home"`: then the agent would read the home
  # in place of the project, and the parts of the settings would depend on two options
  # at once (nix/lib/parts.nix).
  flagValues = {
    files = [
      "project"
      "project-read-only"
    ];

    network = [
      "listed"
      "api"
      "open"
    ];

    nix = [
      true
      false
    ];

    system = [
      true
      false
    ];
  };

  # Words that agent-mode, agent-shell and decline use already: no flag has them.
  reservedFlags = [
    "config"
    "details"
    "help"
    "mode"
    "ro"
    "rw"
    "ssh-linux"
    "ssh-macos"
    "scp"
    "worker"
  ];

  # The text of `--help`: one line that ends with a period.
  helpLine = types.strMatching "[^\n]+[.]";

  flag = types.submodule {
    options = {
      option = lib.mkOption {
        type = types.enum (lib.attrNames flagValues);
        description = "The option of the mode that the flag sets.";
      };

      value = lib.mkOption {
        type = types.either types.bool (types.enum (flagValues.files ++ flagValues.network));

        description = ''
          The value that the flag gives the option: `true` or `false` for `nix` and
          `system`, a value of `files` (not `home`) or of `network`.
        '';
      };

      has = lib.mkOption {
        type = types.nullOr (types.functionTo types.bool);
        default = null;

        description = ''
          Whether a mode (its options, as `programs.agent-sandbox.modes.<name>`) has
          what the flag gives already: then the flag adds nothing. Null: when the
          option has the value.
        '';
      };

      gives = lib.mkOption {
        type = helpLine;
        description = "What the flag gives the mode, for `--help`: \"Give <gives> <note>\".";
      };

      note = lib.mkOption {
        type = helpLine;
        description = "What the agent can do with it, for `--help`.";
      };
    };
  };

  mode = types.submodule {
    options = {
      use = lib.mkOption {
        type = types.strMatching "[^\n]+[.]";

        description = ''
          When to use the mode, for `<agent>-mode --help`: a sentence that ends with a
          period.
        '';
      };

      files = lib.mkOption {
        type = types.enum (flagValues.files ++ [ "home" ]);

        default = "project";

        description = ''
          The files that the agent reads. `project` is the project, read-write.
          `project-read-only` is the project, read-only: for a review of code that you
          do not trust. The flag `--read-only` of `<agent>-mode` gives it. `home` is all
          of the user's home, read-only, but not `homeHidden`. With `home`, the agent
          reaches only its own domains that do not send data to other persons: no other
          domains, no TCP servers, no ssh, not the Nix daemon (`nix`).
        '';
      };

      network = lib.mkOption {
        type = types.enum flagValues.network;

        default = "listed";

        description = ''
          The network that the agent reaches. `listed` is the domains of all agents, its
          own and `domains`. `api` is only the agent's own domains that do not send data
          to other persons, as in the home mode: no TCP servers, no shared MCP servers,
          and no dialog for a domain that is not listed. The flag `--offline` of
          `<agent>-mode` gives it. `open` is all of the network: the agent can send the
          project to any server. The flag `--open` gives it.
        '';
      };

      domains = lib.mkOption {
        type = access.type;
        default = { };

        description = ''
          More domains for this mode only, as `programs.agent-sandbox.domains`. The
          requests of a domain join the requests that the agent has for it.
        '';
      };

      system = lib.mkOption {
        type = types.bool;
        default = false;

        description = ''
          Whether the agent runs the commands that show the system, outside the sandbox
          (host-commands.nix): `systemctl status`, `journalctl`, `ps`, ... On Linux,
          the sandbox also shows `/var/log` read-only (`systemModePaths` in
          sandbox-settings.nix). The flag `--system` of `<agent>-mode` adds it to a
          mode.
        '';
      };

      nix = lib.mkOption {
        type = types.bool;
        default = false;

        description = ''
          Whether the agent connects to the Nix daemon: `nix build`, `nix develop`,
          `nix flake check`. Without it, the Nix commands that need the store fail.
          The daemon builds outside the sandbox, as root, with all of the network: a
          fixed-output derivation downloads any URL, and on macOS each build has the
          network by default. Thus the agent can send the project to any server
          through a build, and such a mode has the danger `high`. The flag `--nix` of
          `<agent>-mode` adds it to a mode.
        '';
      };

      ssh = lib.mkOption {
        type = types.attrsOf sshHost;
        default = { };

        description = ''
          The hosts that the agent reaches with ssh, by the name that it types: `ssh
          <name> <command>`. ssh runs outside the sandbox, with the host's `key`, and
          the agent cannot give it options. The agent runs any command on the host, as
          `user`. Thus such a mode has the danger `high`.
        '';

        example = lib.literalExpression ''
          {
            web = {
              host = "web.example.org";
              user = "agent";
              key = "~/.ssh/agent-sandbox/deploy-web";
            };
          }
        '';
      };
    };
  };

  # The flags of the settings, with the default ones.
  flags = cfg.flags;

  flagNames = lib.attrNames flags;

  # The options that the flags set, in the order of their names.
  flagOptions = lib.unique (map (f: flags.${f}.option) flagNames);

  # A value of an option as the key of its part: JSON has no other keys than strings.
  valueKey = v: if lib.isBool v then lib.boolToString v else v;

  hasFlag =
    m: f:
    if flags.${f}.has != null then flags.${f}.has m else m.${flags.${f}.option} == flags.${f}.value;

  # The mode `m` with the flags of `set`.
  withFlags = m: set: lib.foldl' (acc: f: acc // { ${flags.${f}.option} = flags.${f}.value; }) m set;

  homeRule = "with files = \"home\", the agent reads all of your home. Thus it gets no other network: no network = \"open\", no domains, no ssh, nix = false.";
  apiRule = "with network = \"api\", the agent sends data only to its API. Thus it gets no domains, no ssh and nix = false.";

  # The rules between the options of a mode. A mode breaks a rule when the test of the
  # option `a` and the test of the option `b` are both true. Each rule has only two
  # options, thus agent-mode checks a set of flags one flag and one pair of flags at a
  # time (`modeFlags`).
  rule = reason: a: b: { inherit reason a b; };
  test = option: is: { inherit option is; };
  isHome = test "files" (v: v == "home");
  isApi = test "network" (v: v == "api");
  hasDomains = test "domains" (v: v != { });
  hasSsh = test "ssh" (v: v != { });
  usesNix = test "nix" (v: v);

  rules = [
    # The home mode sends what it reads only to the agent's API.
    (rule homeRule isHome (test "network" (v: v == "open")))
    (rule homeRule isHome hasDomains)
    (rule homeRule isHome hasSsh)
    (rule homeRule isHome usesNix)

    # Each of these sends data to other servers than the agent's API.
    (rule apiRule isApi hasDomains)
    (rule apiRule isApi hasSsh)
    (rule apiRule isApi usesNix)
  ];

  # The rules that `m` does not obey: a reason for each.
  conflicts =
    m:
    lib.unique (
      map (r: r.reason) (lib.filter (r: r.a.is m.${r.a.option} && r.b.is m.${r.b.option}) rules)
    );

  # The rules of one mode: `<what> is <why>.` for each rule that it does not obey.
  modeErrors =
    name: m:
    let
      at = "programs.agent-sandbox.modes.${name}";

      hidden = homePaths.isHidden cfg.homeHidden;
    in
    lib.optional (!isName name) "${at}: the name of a mode must match ${namePattern}."
    ++ lib.optional (
      name == "unsandboxed"
    ) "${at}: unsandboxed is the mode without the sandbox (programs.agent-sandbox.allowUnsandboxed)."
    # `<agent>` and the VS Code extension start this mode. Give more to a mode of its
    # own, or with a flag, which the user starts only when the work needs it.
    ++
      lib.optional
        (name == "sandbox" && (m.files != "project" || m.network != "listed" || m.ssh != { } || m.nix))
        "${at}: the mode that the agent's command starts must have files = \"project\", network = \"listed\", no ssh and nix = false. Make a mode of its own for more, or use the flag --nix."
    ++ map (why: "${at}: ${why}") (conflicts m)
    ++ lib.concatLists (
      lib.mapAttrsToList (
        host: h:
        lib.optional (!isName host) "${at}.ssh.${host}: the name of a host must match ${namePattern}."
        ++
          lib.optional (!hidden h.key)
            "${at}.ssh.${host}.key: ${h.key} must be in a path of programs.agent-sandbox.homeHidden (for example ~/.ssh), thus the home mode does not show it."
      ) m.ssh
    );

  # The errors of the flag `name`: `<what>: <why>.` for each.
  flagErrors =
    name: f:
    let
      at = "programs.agent-sandbox.flags.${name}";
    in
    lib.optional (!isName name) "${at}: the name of a flag must match ${namePattern}."
    ++ lib.optional (lib.elem name reservedFlags) "${at}: --${name} is an option of the commands already."
    ++
      lib.optional (!(lib.elem f.value flagValues.${f.option}))
        "${at}.value: ${builtins.toJSON f.value} is not a value that a flag can give ${f.option} (${
          lib.concatMapStringsSep ", " builtins.toJSON flagValues.${f.option}
        }).";

  # Why the rules do not allow the mode `m` with the flags of `set`, or null. Two flags
  # that set one option (`--offline`, `--open`) do not go together: the variant would
  # not have one of them.
  refusalOf =
    m: set:
    let
      v = withFlags m set;
      lost = lib.filter (f: !hasFlag v f) set;
      option = flags.${lib.head lost}.option;
      clash = lib.filter (f: flags.${f}.option == option) set;
    in
    if m.files == "home" && lib.any (f: flags.${f}.option == "files") set then
      "with files = \"home\", the agent reads your home, and no project. Thus no flag changes files."
    else if lost != [ ] then
      "the flags ${lib.concatMapStringsSep " and " (f: "--${f}") clash} set ${option} in two ways."
    else if conflicts v != [ ] then
      lib.head (conflicts v)
    else
      null;

  # What agent-mode and the sandbox need to know of the flags of the mode `name`. `json`
  # is the settings (`ModeFlags` in agentsandbox.lib): the mode's value of each option
  # that a flag sets, whether the mode has each flag, takes it or refuses it, and the
  # pairs of flags that it refuses. A set of flags breaks a rule only when one flag or
  # one pair of them does: each rule has two options. `variants` has the mode with
  # each value of these options that the mode or a flag that it takes gives, for the
  # parts of its settings (`partsOf` in sandbox.nix).
  flagsOf =
    name: m:
    let
      takes = lib.filter (f: !hasFlag m f && refusalOf m [ f ] == null) flagNames;

      pairs = lib.concatLists (
        lib.imap0 (
          i: f:
          map (g: [
            f
            g
          ]) (lib.drop (i + 1) takes)
        ) takes
      );

      valuesOf =
        option:
        lib.unique (
          [ m.${option} ] ++ map (f: flags.${f}.value) (lib.filter (f: flags.${f}.option == option) takes)
        );
    in
    {
      json = {
        mode = name;

        values = map (option: {
          inherit option;
          value = valueKey m.${option};
        }) flagOptions;

        flags = map (
          f:
          let
            reason = refusalOf m [ f ];
          in
          {
            name = f;
            inherit (flags.${f}) option;
            value = valueKey flags.${f}.value;

            status =
              if hasFlag m f then
                "Has"
              else if reason != null then
                {
                  "$type" = "Refused";
                  inherit reason;
                }
              else
                "Takes";
          }
        ) flagNames;

        pairs = lib.concatMap (
          pair:
          let
            reason = refusalOf m pair;
          in
          lib.optional (reason != null) {
            flags = pair;
            inherit reason;
          }
        ) pairs;
      };

      # Each flag and each pair of flags that the mode takes, for the test of the parts
      # (`partsMismatches` in sandbox.nix): the mode with them.
      checked = map (set: {
        inherit set;
        mode = withFlags m set;
      }) (map (f: [ f ]) takes ++ lib.filter (pair: refusalOf m pair == null) pairs);

      variants = lib.concatMap (
        option:
        map (value: {
          inherit option;
          value = valueKey value;
          mode = m // {
            ${option} = value;
          };
        }) (valuesOf option)
      ) flagOptions;
    };

  # Why `variant` (`<mode>+<flag>+...`, as `AGENT_SANDBOX_MODE` has it) is not a mode
  # with flags that it takes, or null.
  variantError =
    variant:
    let
      words = lib.splitString "+" variant;
      name = lib.head words;
      set = lib.tail words;
      m = cfg.modes.${name};
      unknown = lib.filter (f: !(flags ? ${f})) set;
      had = lib.filter (f: hasFlag m f) set;
    in
    if !(cfg.modes ? ${name}) then
      "${name} is not a mode (${lib.concatStringsSep ", " (lib.attrNames cfg.modes)})."
    else if unknown != [ ] then
      "${lib.head unknown} is not a flag (${lib.concatStringsSep ", " flagNames})."
    else if had != [ ] then
      "the mode ${name} has --${lib.head had} already."
    else if set != lib.sort lib.lessThan (lib.unique set) then
      "give each flag once, in the order of the names: ${
        lib.concatStringsSep "+" ([ name ] ++ lib.sort lib.lessThan (lib.unique set))
      }."
    else
      lib.mapNullable (
        why: "the mode ${name} does not take ${lib.concatMapStringsSep " " (f: "--${f}") set}: ${why}"
      ) (refusalOf m set);
in
{
  options.programs.agent-sandbox.modes = lib.mkOption {
    type = types.attrsOf mode;

    description = ''
      The modes of the agents, by name: `<agent>-mode <name>` starts one. `sandbox` is
      the mode of `<agent>` itself. The definitions merge with the default modes
      (`sandbox`, `home`), thus a new name adds a mode. The flags `--nix`, `--offline`,
      `--open`, `--read-only` and `--system` set `nix`, `network`, `files` or
      `system` in any mode. `<agent>-mode --help` shows the danger of each
      mode, from its capabilities.
    '';

    example = lib.literalExpression ''
      {
        deploy-web = {
          use = "a deploy to web.example.org.";
          domains."api.example.org" = coding-agent-sandbox.lib.access.readOnly;
          ssh.web = {
            host = "web.example.org";
            user = "agent";
            key = "~/.ssh/agent-sandbox/deploy-web";
          };
        };
      }
    '';
  };

  options.programs.agent-sandbox.flags = lib.mkOption {
    type = types.attrsOf flag;

    description = ''
      The flags of `<agent>-mode` and `agent-shell`, by name (`--<name>`). Each sets
      one option of a mode (`option`) to a value (`value`), in each mode that takes it
      (the rules between the options decide). The definitions merge with the default
      flags (`--nix`, `--offline`, `--open`, `--read-only`, `--system`), thus a new name
      adds a flag. A flag can only give a value that the sandbox knows already, as
      `programs.agent-sandbox.modes.<name>` has it.
    '';

    example = lib.literalExpression ''
      {
        # For a mode with the open network: back to the listed domains.
        listed = {
          option = "network";
          value = "listed";
          gives = "only the listed domains: GitHub and npm read-only, the Nix cache.";
          note = "The agent cannot send the project to other servers.";
        };
      }
    '';
  };

  options.programs.agent-sandbox.modeFlags = lib.mkOption {
    type = types.raw;
    internal = true;
    readOnly = true;

    description = ''
      The flags of `<agent>-mode` (`--nix`, `--open`, ...). `help` has the name and the
      help of each flag. `modes` has, by the name of the mode, what agent-mode and the
      sandbox need to know of its flags (`json`), and the mode with each value of the
      options that the flags set (`variants`). `options` has the options that the flags
      set. `variantError` tells why a name of a variant (`sandbox+open`) is wrong, or
      gives null. `valueKey` gives the key of a value of an option in the parts.
    '';

    default = {
      help = map (f: {
        name = f;
        inherit (flags.${f}) gives note;
      }) flagNames;

      modes = lib.mapAttrs flagsOf cfg.modes;
      options = flagOptions;
      inherit variantError valueKey;
    };
  };

  config.programs.agent-sandbox = {
    # The default flags. A definition of a name adds a flag.
    flags = {
      nix = {
        option = "nix";
        value = true;
        gives = "the Nix daemon: nix build, nix develop, nix flake check.";
        note = "A build runs outside the sandbox, and reaches all of the network.";
      };

      # The home mode has the network of `api` already (sandbox.nix).
      offline = {
        option = "network";
        value = "api";
        has = m: m.network == "api" || m.files == "home";
        gives = "only the agent's API: not GitHub, npm, the Nix cache or the other listed domains.";
        note = "All that the agent reads goes only to its vendor. For code that you do not trust.";
      };

      open = {
        option = "network";
        value = "open";
        gives = "all of the network: the login, or a download from a domain that the list does not have.";
        note = "The agent can send the project to any server.";
      };

      # The home mode shows the home read-only, and no project.
      read-only = {
        option = "files";
        value = "project-read-only";
        has = m: m.files != "project";
        gives = "the project read-only: the agent reads it, and changes nothing.";
        note = "For a review of code that you do not trust, with --offline.";
      };

      system = {
        option = "system";
        value = true;
        gives = "the commands that show the system: systemctl status, journalctl, ps.";
        note = "They run outside the sandbox, and change nothing.";
      };
    };

    modes = {
      sandbox.use = "most work.";

      home = {
        files = "home";
        system = true;
        use = ''questions about your home, for example "what can I clean up?". Start it in your home.'';
      };
    };

    assertions = [
      {
        assertion = cfg.modes ? sandbox;
        message = "programs.agent-sandbox.modes: the mode sandbox is not there. The agent's command starts it.";
      }
    ]
    ++
      map
        (message: {
          assertion = false;
          inherit message;
        })
        (
          lib.concatLists (lib.mapAttrsToList modeErrors cfg.modes ++ lib.mapAttrsToList flagErrors cfg.flags)
        );
  };
}
