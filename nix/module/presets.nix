# The presets: sets of network domains that all agents reach, each on or off
# (`programs.agent-sandbox.presets.<name>`). Each adds to `programs.agent-sandbox.domains`
# (network.nix). Review this file to see what an agent can reach.
#
# Each domain is a way for an agent to send data out (with a token of its own), so add
# one only for a reason. Each domain gets only the requests that the agents need
# (`allow`, `readOnly`, lib.nix). Add a method or a path only when a request fails
# (HTTP status 403 from the proxy).
#
# Java programs (coursier, scala-cli, Bloop, Metals) do not use the proxy
# (HTTPS_PROXY), thus with nono they reach no network. They download only in the
# open-network mode.
{ config, lib, ... }:
let
  cfg = config.programs.agent-sandbox.presets;
  access = import ./lib.nix { inherit lib; };

  # Each preset: whether it is on by default, its description, and its domains.
  presets = with access; {
    github = {
      default = true;
      description = "GitHub, read-only: git's clone and fetch, its API, its downloads.";

      domains = {
        # The source of projects (git), and the flake inputs (the Nix client fetches
        # them from api.github.com and codeload.github.com as it evaluates).
        # Read-only, and git's fetch (POST to git-upload-pack, `*` is one segment of the
        # path). A push (POST to git-receive-pack) fails.
        "github.com" = readOnly ++ allow [ "POST" ] "/*/*/git-upload-pack";
        "api.github.com" = readOnly;
        "codeload.github.com" = readOnly;
        "raw.githubusercontent.com" = readOnly;

        # The downloads of GitHub's releases (for example, from an npm package's
        # install script).
        "objects.githubusercontent.com" = readOnly;
        "release-assets.githubusercontent.com" = readOnly;
      };
    };

    npm = {
      default = true;

      description = ''
        npm's registry, read-only, and its audit. Claude Code and Codex install and update
        themselves from it.
      '';

      # The packages of the projects, and Claude Code and Codex. Read-only: with a token,
      # an agent could publish a package (PUT). Also npm's audit, which sends the names
      # and versions of the project's packages: the current endpoint and the endpoint
      # of old npm releases.
      # A scoped package's path has an encoded `/` (`/@scope%2fname`). nono lets it
      # through only with a patch (packages/nono/package.nix). Without rules, an agent
      # could publish. See docs/agent-sandbox.md, "Scoped npm packages".
      domains."registry.npmjs.org" =
        readOnly
        ++ allow [ "POST" ] "/-/npm/v1/security/advisories/bulk"
        ++ allow [ "POST" ] "/-/npm/v1/security/audits/quick";
    };

    nixCache = {
      default = true;
      description = "The Nix binary cache and the global flake registry, read-only.";

      domains = {
        # The daemon downloads what it builds outside the sandbox. The agent reads it,
        # for example, to see if the cache has a package.
        "cache.nixos.org" = readOnly;

        # The Nix client in the sandbox reads the global flake registry for a name
        # such as `nixpkgs#hello`. The registry gives nixpkgs as the tarball of a
        # channel (`/<channel>/nixexprs.tar.zst`), and the client downloads it. Only
        # these files.
        "channels.nixos.org" = readOnlyUnder "/flake-registry.json" ++ readOnlyUnder "/*/nixexprs.tar.zst";

        # A channel's URL redirects to its release here.
        "releases.nixos.org" = readOnlyUnder "/nixos/**" ++ readOnlyUnder "/nixpkgs/**";
      };
    };

    maven = {
      default = false;
      description = "Maven Central, read-only.";

      # What the agents read there (for example, the releases of a library). The Java
      # build tools do not use the proxy, thus they do not download from it.
      domains = {
        "repo1.maven.org" = readOnly;
        "repo.maven.apache.org" = readOnly;
      };
    };

    nonoDocs = {
      default = false;
      description = "nono's website, read-only, for the work on the sandbox's profile.";
      domains."nono.sh" = readOnly;
    };
  };
in
{
  options.programs.agent-sandbox.presets = lib.mapAttrs (
    _: preset:
    lib.mkOption {
      type = lib.types.bool;
      inherit (preset) default description;
    }
  ) presets;

  config.programs.agent-sandbox.domains = lib.mkMerge (
    lib.mapAttrsToList (name: preset: lib.mkIf cfg.${name} preset.domains) presets
  );
}
