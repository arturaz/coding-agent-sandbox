# The sandbox of the coding agents (module/) in a Home Manager home: its commands
# in `home.packages`, the agents' home, and the rules of the settings in Home
# Manager's `assertions`. See docs/agent-sandbox.md.
{ config, lib, ... }:
let
  cfg = config.programs.agent-sandbox;
  homePaths = import ./module/home-paths.nix { inherit lib; };
in
{
  imports = [ ./module ];

  options.programs.agent-sandbox.enable = lib.mkEnableOption "the coding agents in their sandbox";

  config = lib.mkIf cfg.enable {
    assertions = map (a: { inherit (a) assertion message; }) cfg.assertions;
    home.packages = [ cfg.package ];

    # Creates each sandbox home with mode 0700 before other modules write files into it
    # (after this step: `lib.hm.dag.entryAfter [ "agentSandboxHome" ]`).
    home.activation.agentSandboxHome = lib.hm.dag.entryAfter [ "writeBoundary" ] ''
      for rel in ${lib.escapeShellArgs (map homePaths.relative cfg.profileHomes)}; do
        run mkdir -p -m 0700 "$HOME/$rel"
      done
    '';
  };
}
