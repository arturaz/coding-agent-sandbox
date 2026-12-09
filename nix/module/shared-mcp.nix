# Shared MCP servers (`programs.agent-sandbox.sharedMcp`): one sandboxed Streamable
# HTTP MCP server per workspace, shared by all agents in that workspace through
# `agent-mcp`. See docs/agent-sandbox.md.
{
  config,
  lib,
  ...
}:
let
  cfg = config.programs.agent-sandbox;
  access = import ./lib.nix { inherit lib; };
  homePaths = import ./home-paths.nix { inherit lib; };
  inherit (lib) types;
in
{
  options.programs.agent-sandbox = {
    mcpProxyPackage = lib.mkOption {
      type = types.nullOr types.package;
      default = null;
      visible = false;
      internal = true;

      description = ''
        Removed. `agent-mcp` bridges stdio to Streamable HTTP itself.
      '';
    };

    sharedMcp = lib.mkOption {
      default = { };

      description = ''
        Shared Streamable HTTP MCP servers, by name. Each server runs in its own peer
        sandbox for each workspace, with the project read-write and the listed network
        domains (no agent APIs). Agents connect to it with `agent-mcp <name>` in their
        MCP settings. The server starts on the first connection and stops when the last
        connection closes.
      '';

      type = types.attrsOf (
        types.submodule {
          options = {
            command = lib.mkOption {
              type = types.nonEmptyListOf types.str;

              description = ''
                The command (program first, then its arguments) that starts the HTTP MCP
                server in its sandbox. Its environment has `AGENT_MCP_WORKSPACE` (the
                workspace root) and `AGENT_MCP_PORT` (the loopback TCP port to listen
                on).
              '';
            };

            endpoint = lib.mkOption {
              type = types.strMatching "/.*";
              default = "/mcp";

              description = ''
                The HTTP path of the MCP endpoint on the server.
              '';
            };

            transport = lib.mkOption {
              type = types.nullOr (
                types.enum [
                  "streamablehttp"
                  "sse"
                ]
              );

              default = null;
              visible = false;
              internal = true;

              description = ''
                Removed. `agent-mcp` speaks Streamable HTTP only.
              '';
            };

            readyTimeout = lib.mkOption {
              type = types.ints.positive;
              default = 30;

              description = ''
                How many seconds `agent-mcp-host` waits for the server to listen on its
                socket after it starts.
              '';
            };

            domains = lib.mkOption {
              type = access.type;
              default = { };

              description = ''
                Extra network domains for this server's sandbox, on top of
                `programs.agent-sandbox.domains`.
              '';
            };

            readOnly = lib.mkOption {
              type = types.listOf homePaths.type;
              default = [ ];

              description = ''
                Extra paths of the user's home (`~/<path>`) that this server's sandbox
                can read, on top of `programs.agent-sandbox.readOnly`.
              '';
            };
          };
        }
      );
    };
  };

  config.programs.agent-sandbox.assertions = [
    {
      assertion = cfg.mcpProxyPackage == null;
      message = "programs.agent-sandbox.mcpProxyPackage was removed: agent-mcp bridges stdio to Streamable HTTP itself.";
    }
  ]
  ++ lib.concatLists (
    lib.mapAttrsToList (name: server: [
      {
        assertion = builtins.match "[a-z0-9][a-z0-9_-]*" name != null;
        message = "programs.agent-sandbox.sharedMcp: ${name} is not a server name (lowercase letters, digits, '-' and '_').";
      }

      {
        assertion = server.transport == null;
        message = "programs.agent-sandbox.sharedMcp.${name}.transport was removed: agent-mcp speaks Streamable HTTP only.";
      }
    ]) cfg.sharedMcp
  );
}
