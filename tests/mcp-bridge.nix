# A NixOS VM check of the Streamable HTTP MCP bridge (`scala/lib/McpBridge.scala`).
# mcp-bridge.py drives `agent-mcp slow` inside `agent-shell claude` against
# slow-mcp.py and checks slow responses, parallel requests, and error recovery.
{
  pkgs,
  mkAgentSandbox,
  allAgents,
}:
let
  slowMcp = pkgs.writers.writePython3Bin "slow-mcp" { } (builtins.readFile ./slow-mcp.py);

  commands = mkAgentSandbox {
    inherit pkgs;

    modules = [
      allAgents
      {
        programs.agent-sandbox = {
          shellPackages = [ pkgs.python3 ];
          sharedMcp.slow.command = [ (pkgs.lib.getExe slowMcp) ];
        };
      }
    ];
  };
in
pkgs.testers.runNixOSTest {
  name = "mcp-bridge";

  nodes.machine = {
    imports = [ ../nix/nixos.nix ];
    users.users.alice.isNormalUser = true;

    environment.systemPackages = [
      commands
      pkgs.git
      pkgs.python3
    ];

    virtualisation.memorySize = 1024;
  };

  testScript = builtins.readFile ./mcp-bridge.py;
}
