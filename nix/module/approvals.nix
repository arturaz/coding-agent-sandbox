# The approval of requests to domains that are not listed (`programs.agent-sandbox.approvals`).
# In place of HTTP status 403, nono's proxy holds such a request and asks
# agent-approve (scala/mains/AgentApprove.scala), outside the sandbox. It shows a
# dialog, with the method and URL of an HTTPS request: deny, deny or allow for the
# session, or always deny or allow (in `remembered`). "Always allow" asks for the
# paths that it covers (`pathEditor`). sandbox.nix gives each sandbox
# with the listed network (not the home mode, not the install sandbox) its approval
# (`Approval` in agent-sandbox). See docs/agent-sandbox.md.
{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib) types;
  cfg = config.programs.agent-sandbox.approvals;
  homePaths = import ./home-paths.nix { inherit lib; };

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
        it (in all agents and projects, see `remembered`). Without an answer in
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

    remembered = lib.mkOption {
      type = homePaths.type;
      readOnly = true;
      default = "${config.programs.agent-sandbox.stateDir}/approvals";

      description = ''
        The file with your answers "Always deny" and "Always allow", outside the
        sandbox, on this machine only. One line for each answer:
        `allow example.com:443 GET /v1/**` for one method of HTTPS requests and the
        paths that match the pattern, `deny example.com:443 POST` for all paths of one
        method, or `deny example.com:8443` for all requests and connections. The last
        line that applies wins. To forget an answer, remove its lines. Then the dialog
        asks again, in the next session.
      '';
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
}
