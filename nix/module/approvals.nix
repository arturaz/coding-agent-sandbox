# The approval of requests to domains that are not listed (`programs.agent-sandbox.approvals`).
# In place of HTTP status 403, nono's proxy holds such a request and asks
# agent-approve (scala/mains/AgentApprove.scala), outside the sandbox. It applies the
# rules of the agent and profile: those of `rules`, and those in its file in `saved`.
# Without a rule, it shows a dialog, with the method and URL of an HTTPS request:
# deny, deny or allow for the session, or always deny or allow (a rule in `saved`).
# "Always allow" asks for the paths that it covers (`pathEditor`). `agent-approvals`
# (scala/mains/AgentApprovals.scala) prints the saved rules as Nix for `rules`.
# sandbox.nix gives each sandbox with the listed network (not the home mode, not the
# install sandbox) its approval (`Approval` in agent-sandbox). See
# docs/agent-sandbox.md.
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
  homePaths = import ./home-paths.nix { inherit lib; };
  sandboxSettings = import ./sandbox-settings.nix { inherit config lib pkgs; };

  scriptsCommand = import ../lib/scripts-command.nix {
    inherit pkgs lib;
    package = top.programPackage;
  };

  # The agents and profiles that have rules: each instance (profiles.nix), and the
  # shell (`agent-shell`).
  instances = lib.attrNames top.agentInstances ++ [ "agent-shell" ];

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

  # The dialog of the system. Its arguments: the seconds that it waits, the title and
  # the text. It prints a word of `Answer` in agent-approve.
  dialog =
    if pkgs.stdenv.hostPlatform.isDarwin then
      pkgs.writeShellApplication {
        name = "agent-approval-dialog";
        runtimeInputs = [ pkgs.coreutils ];
        text = builtins.readFile ./outside/approval-dialog-macos.sh;
      }
    else
      pkgs.writeShellApplication {
        name = "agent-approval-dialog";
        runtimeInputs = [
          pkgs.libnotify
          pkgs.coreutils
          pkgs.gnused
        ];
        text = builtins.readFile ./outside/approval-dialog-linux.sh;
      };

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
        The rules of the dialog, for each agent and profile (`claude`, `claude-work`,
        `agent-shell`), then for each destination (`<host>:<port>`). A request that a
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
        if cfg.enable then
          scriptsCommand {
            name = "agent-approvals";

            settings.instances = map (name: {
              inherit name;
              rules = ruleLists.${name} or [ ];
              saved = "${cfg.saved}/${name}";
            }) instances;
          }
        else
          null;

      description = "`agent-approvals`, which prints the saved rules as Nix for `rules`.";
    };

    pathEditor = lib.mkOption {
      type = types.package;
      internal = true;
      default = pathEditor;

      description = ''
        The program that asks for the paths that "Always allow" covers, for an HTTPS
        request (`pathEditor` in agent-approve): on Linux a window with a text field
        (zenity), on macOS a dialog (osascript). Its arguments: the seconds that it
        waits, the title, the text and the path to start with. It prints the pattern
        of paths: `*` is any text in one segment, `**` is zero or more segments. The
        tests give a program that answers without a person.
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
    }) errors;
  };
}
