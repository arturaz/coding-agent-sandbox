# The commands of the coding agents in their sandbox (default.nix) without Home
# Manager: a package for `nix profile install`. `modules` give the settings (at least
# `programs.agent-sandbox.nonoPackage`). The evaluation stops with the message of each
# rule of the settings that is false. See docs/agent-sandbox.md.
{ pkgs, modules }@args:
let
  inherit (pkgs) lib;
  inherit (import ./lib/checks.nix { inherit lib; }) check checkArgs;

  cfg =
    (lib.evalModules {
      modules = [
        ./module
        { _module.args.pkgs = pkgs; }
      ]
      ++ modules;
    }).config.programs.agent-sandbox;

  failed = map (a: a.message) (lib.filter (a: !a.assertion) cfg.assertions);
in
assert checkArgs "agent-sandbox's standalone.nix" {
  pkgs = check.attrs;
  modules = check.list;
} args;
lib.throwIf (failed != [ ]) "The settings of the agents' sandbox:\n${
  lib.concatMapStringsSep "\n" (m: "- ${m}") failed
}" cfg.package
