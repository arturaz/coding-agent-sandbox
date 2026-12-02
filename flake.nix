{
  description = "Claude Code, Codex and the Antigravity CLI in a sandbox: bubblewrap and nono on Linux, nono with Seatbelt on macOS";

  # The packages (nono 0.82 with its patch, the Scala Native program) come from this
  # nixpkgs. Do not let `nixpkgs` follow your own: the binary cache has the builds of
  # this one only.
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  # Only for the checks: a Home Manager home with the module.
  inputs.home-manager.url = "github:nix-community/home-manager";
  inputs.home-manager.inputs.nixpkgs.follows = "nixpkgs";

  # default.nix: the flake for Nix without flakes.
  inputs.flake-compat.url = "github:edolstra/flake-compat";
  inputs.flake-compat.flake = false;

  outputs =
    {
      self,
      nixpkgs,
      home-manager,
      ...
    }:
    let
      inherit (nixpkgs) lib;

      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "aarch64-darwin"
      ];

      forSystems = f: lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});

      # The flake's builds for `system`: also for a system that is not in `systems`.
      builds =
        system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
        in
        {
          nono = pkgs.callPackage ./packages/nono/package.nix { };
          agent-sandbox = pkgs.callPackage ./packages/agent-sandbox.nix { };
        };

      # The module's packages: the flake's builds, which its binary cache has.
      defaults =
        { lib, pkgs, ... }:
        let
          own = builds pkgs.stdenv.hostPlatform.system;
        in
        {
          programs.agent-sandbox = {
            nonoPackage = lib.mkDefault own.nono;
            programPackage = lib.mkDefault own.agent-sandbox;
          };
        };

      # Turns on all agents, also each agent that a later release adds.
      allAgents =
        { config, lib, ... }:
        {
          programs.agent-sandbox.enabledAgents = lib.attrNames config.programs.agent-sandbox.agents;
        };

      mkAgentSandbox =
        {
          pkgs,
          modules ? [ ],
        }:
        import ./nix/standalone.nix {
          inherit pkgs;
          modules = [ defaults ] ++ modules;
        };
    in
    {
      # A Home Manager home: `programs.agent-sandbox.enable = true;`.
      homeManagerModules.default = {
        imports = [
          ./nix/home-manager.nix
          defaults
        ];
      };

      # NixOS: what the agents' programs need from the system (nix-ld).
      nixosModules.default = ./nix/nixos.nix;

      lib = {
        # The commands without Home Manager, as one package: `{ pkgs, modules }`.
        inherit mkAgentSandbox;

        # A module that turns on all agents (`programs.agent-sandbox.enabledAgents`), also
        # each agent that a later release adds.
        inherit allAgents;

        # The access of a domain, for `programs.agent-sandbox.domains`: `readOnly`,
        # `readOnlyUnder`, `allow`, `any`.
        access = import ./nix/module/lib.nix { inherit lib; };

        # The commands that install an agent from its vendor on the first use.
        selfUpdating = import ./nix/lib/self-updating.nix;
      };

      packages = forSystems (
        pkgs:
        builds pkgs.stdenv.hostPlatform.system
        // {
          # The commands with the default settings and all agents: `nix profile install`.
          default = mkAgentSandbox {
            inherit pkgs;
            modules = [ allAgents ];
          };
        }
      );

      checks = forSystems (
        pkgs:
        import ./tests {
          inherit
            pkgs
            home-manager
            mkAgentSandbox
            self
            ;
        }
      );
    };
}
