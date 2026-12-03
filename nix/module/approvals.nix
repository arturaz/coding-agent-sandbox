# The approval of requests to domains that are not listed (`programs.agent-sandbox.approvals`).
# In place of HTTP status 403, nono's proxy holds such a request and asks
# agent-approve (scala/mains/AgentApprove.scala), outside the sandbox. It shows a
# dialog: deny, allow once, or allow for the session. sandbox.nix gives each sandbox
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

  # The dialog of the system. Its arguments: the seconds that it waits, the title and
  # the text. It prints `deny`, `once` or `session`.
  dialog =
    if pkgs.stdenv.hostPlatform.isDarwin then
      pkgs.writeShellApplication {
        name = "agent-approval-dialog";
        text = builtins.readFile ./outside/approval-dialog-macos.sh;
      }
    else
      pkgs.writeShellApplication {
        name = "agent-approval-dialog";
        runtimeInputs = [
          pkgs.libnotify
          pkgs.coreutils
        ];
        text = builtins.readFile ./outside/approval-dialog-linux.sh;
      };
in
{
  options.programs.agent-sandbox.approvals = {
    enable = lib.mkOption {
      type = types.bool;
      default = true;

      description = ''
        Whether a request to a domain that is not listed asks you, in a dialog, in place
        of HTTP status 403 from the proxy. You deny it, allow it once, or allow the
        domain for the rest of the session. Without an answer in `timeout` seconds, the
        proxy refuses it. An allowed domain gets all requests, without request rules:
        the agent can send data to it. Thus allow only a domain that you know, and that
        the work needs. To always allow a domain, add it to
        `programs.agent-sandbox.domains`. Not in the home mode: it sends data only to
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

    dialog = lib.mkOption {
      type = types.package;
      internal = true;
      default = dialog;

      description = ''
        The program that asks the user (`dialog` in agent-approve): on Linux a
        notification with buttons (notify-send), on macOS a dialog (osascript). Its
        arguments: the seconds that it waits, the title and the text. It prints `deny`,
        `once` or `session`. The tests give a program that answers without a person.
      '';
    };
  };
}
