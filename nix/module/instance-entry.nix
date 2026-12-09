# An entry of the settings that names an agent, one of its profiles and one of the modes
# (`summarize.order` in summarize.nix, `workers.<name>` in workers.nix): its options,
# the agent instance that it names (`agentInstances`, profiles.nix), and why it names
# none.
{ lib, cfg }:
let
  inherit (lib) types;
in
rec {
  # The options of an entry, for a submodule.
  options = {
    agent = lib.mkOption {
      type = types.str;
      description = "The agent's name in `programs.agent-sandbox.agents`.";
    };

    profile = lib.mkOption {
      type = types.nullOr types.str;
      default = null;

      description = ''
        The profile's name in `programs.agent-sandbox.profiles.<agent>`. Null: the
        default profile, or the agent itself when it has no profiles.
      '';
    };

    mode = lib.mkOption {
      type = types.nullOr types.str;
      default = null;

      description = ''
        The mode's name in `programs.agent-sandbox.modes`, or the name of a variant
        of it with flags (`sandbox+open`, `modeFlags` in modes.nix). Null: the main
        command of the agent or of the profile (the mode `sandbox`, or no
        agent-sandbox on a profile with `externallySandboxed`). A profile with
        `externallySandboxed` has no modes, thus its mode is null.
      '';
    };
  };

  # The name of the instance that `e` names, or null when there is none.
  instanceOf =
    e:
    let
      matches = lib.filterAttrs (
        _: i: i.agent == e.agent && (if e.profile == null then i.isDefault else i.profile == e.profile)
      ) cfg.agentInstances;
    in
    if matches == { } then null else lib.head (lib.attrNames matches);

  # The mode of `e` without its flags (`sandbox` of `sandbox+open`).
  baseMode = e: lib.head (lib.splitString "+" e.mode);

  # What is wrong with `e`, the entry at the option `at`, as messages. `can` says
  # whether the instance of this name can do the work. `cannot e` says why not: it
  # follows the name of the agent and its profile.
  errorsOf =
    {
      at,
      can,
      cannot,
    }:
    e:
    let
      name = instanceOf e;
      what = "${e.agent}${lib.optionalString (e.profile != null) " (profile ${e.profile})"}";
    in
    if !(cfg.activeAgents ? ${e.agent}) then
      [
        "${at}: ${e.agent} is not an agent of programs.agent-sandbox.enabledAgents (${lib.concatStringsSep ", " (lib.attrNames cfg.activeAgents)})."
      ]
    else if name == null then
      [ "${at}: ${what}: programs.agent-sandbox.profiles.${e.agent} has no such profile." ]
    else
      lib.optional (!(can name)) "${at}: ${what} ${cannot e}"
      ++ lib.optional (
        e.mode != null && cfg.modeFlags.variantError e.mode != null
      ) "${at}: ${what}: ${e.mode}: ${cfg.modeFlags.variantError e.mode}"
      ++
        lib.optional (e.mode != null && cfg.agentInstances.${name}.externallySandboxed)
          "${at}: ${what}: an outside sandbox contains it (externallySandboxed), thus it has no modes. Remove the mode.";
}
