# The sandbox of the coding agents (module/) in a Home Manager home: its commands
# in `home.packages`, the agents' home, and the rules of the settings in Home
# Manager's `assertions`. See docs/agent-sandbox.md.
{ config, lib, ... }:
let
  cfg = config.programs.agent-sandbox;
  homePaths = import ./module/home-paths.nix { inherit lib; };

  # `cd-shared-mcp [server]` goes to the state directory of a shared MCP server for the
  # project of the working directory (`agent-mcp --state-dir`). A program cannot change
  # the directory of its shell, thus this is a shell function. bash and zsh both read it.
  cdSharedMcp = lib.mkIf (cfg.sharedMcp != { }) ''
    cd-shared-mcp() {
      local dir
      dir=$(agent-mcp --state-dir "$@") && cd "$dir"
    }
  '';
in
{
  imports = [ ./module ];

  options.programs.agent-sandbox.enable = lib.mkEnableOption "the coding agents in their sandbox";

  config = lib.mkIf cfg.enable {
    assertions = map (a: { inherit (a) assertion message; }) cfg.assertions;
    home.packages = [ cfg.package ];
    programs.bash.initExtra = cdSharedMcp;
    programs.zsh.initContent = cdSharedMcp;

    # The files of Home Manager's current generation: its activation links them into
    # the home, also into the agents' homes. The agents cannot change Home Manager's
    # state. When the activation does not use `xdg.stateHome` (another XDG_STATE_HOME),
    # the links do not agree, and the check records each target as before.
    programs.agent-sandbox.trustedLinks =
      let
        stateHome = config.xdg.stateHome;
        homeDir = "${config.home.homeDirectory}/";
      in
      lib.mkDefault (
        if lib.hasPrefix homeDir stateHome then
          "~/${lib.removePrefix homeDir stateHome}/home-manager/gcroots/current-home/home-files"
        else
          null
      );

    # Creates each sandbox home with mode 0700 before other modules write files into it
    # (after this step: `lib.hm.dag.entryAfter [ "agentSandboxHome" ]`).
    home.activation.agentSandboxHome = lib.hm.dag.entryAfter [ "writeBoundary" ] ''
      for rel in ${lib.escapeShellArgs (map homePaths.relative cfg.profileHomes)}; do
        run mkdir -p -m 0700 "$HOME/$rel"
      done
    '';
  };
}
