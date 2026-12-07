# Settings that depend on options, as a base and one part for each value of each
# option. Then the number of settings grows with the number of values, not with the
# number of their combinations. A program merges the base with the part of each
# option's value when it starts (`merge`, and `SettingsParts` in agentsandbox.lib).
#
# `split` finds the parts. It compares the settings of each value of each option with
# the base settings:
# - A value that only one option changes goes into the parts of that option: each of
#   them has the value, and the base does not.
# - In an attribute set that two options change, it compares each attribute again.
# - A list that two options change stays in the base. Each part has only the items
#   that its value adds at the end.
# - Any other change by two options is an error: the parts cannot hold it.
#
# The merge of the base with the parts of the values of the options gives the
# settings of these values, if each option changes the settings independently. A
# test compares the two (`partsMismatches` in nix/module/sandbox.nix).
{ lib }:
let
  inherit (import ./checks.nix { inherit lib; }) check checkArgs;

  # The value of an attribute that the settings do not have. A part without the
  # attribute does not have it either (not null).
  missing = {
    __partsMissing = true;
  };

  # An attribute set that is not a derivation (JSON has a derivation as its path), nor
  # `missing`.
  isSet = v: lib.isAttrs v && !lib.isDerivation v && !(v ? __partsMissing);

  # The result of `go` for a value that is not there: in the base, or in a part.
  absent = {
    present = false;
  };

  present = value: {
    present = true;
    inherit value;
  };

  # The base value and the value of each part at `path`. `base` is the base value, and
  # each of `variants` has the option, and the value of its settings at `path` in
  # `settings`.
  go =
    path: base: variants:
    let
      changers = lib.unique (map (v: v.option) (lib.filter (v: v.settings != base) variants));
      values = map (v: v.settings) variants;
      where = if path == "" then "the settings" else path;
    in
    if changers == [ ] then
      {
        base = if base == missing then absent else present base;
        parts = map (_: absent) variants;
      }
    else if lib.length changers == 1 then
      {
        base = absent;
        parts = map (
          v: if v.option == lib.head changers && v.settings != missing then present v.settings else absent
        ) variants;
      }
    else if isSet base && lib.all isSet values then
      let
        keys = lib.unique (lib.attrNames base ++ lib.concatMap lib.attrNames values);

        results = map (key: {
          inherit key;

          result = go (if path == "" then key else "${path}.${key}") (base.${key} or missing) (
            map (v: v // { settings = v.settings.${key} or missing; }) variants
          );
        }) keys;

        attrsOf =
          pick:
          lib.listToAttrs (
            lib.concatMap (
              r:
              let
                p = pick r.result;
              in
              lib.optional p.present (lib.nameValuePair r.key p.value)
            ) results
          );
      in
      {
        base = present (attrsOf (r: r.base));
        parts = lib.imap0 (i: _: present (attrsOf (r: lib.elemAt r.parts i))) variants;
      }
    else if
      lib.isList base && lib.all (v: lib.isList v && lib.take (lib.length base) v == base) values
    then
      {
        base = present base;

        parts = map (
          v:
          let
            added = lib.drop (lib.length base) v.settings;
          in
          if added == [ ] then absent else present added
        ) variants;
      }
    else
      throw "parts.split: ${lib.concatStringsSep " and " changers} change ${where}, but not as an attribute set or as a list that grows at its end. Thus the parts cannot hold it.";
in
{
  # The base and the parts of settings that depend on options. `base` is the settings
  # with the base value of each option. Each of `variants` has an option (`option`), a
  # value of it (`value`), and the settings with that value and the base values of the
  # other options (`settings`). The result has `base`, and `parts`: one for each of
  # `variants`, with `option`, `value` and `settings`, the attributes that it adds to
  # `base`.
  split =
    args@{ base, variants }:
    assert checkArgs "parts.split" {
      base = check.attrs;
      variants = check.listOf (
        check.record {
          option = check.text;
          value = check.text;
          settings = check.attrs;
        }
      );
    } args;
    let
      result = go "" base variants;
    in
    {
      base = result.base.value;

      parts = lib.zipListsWith (v: p: {
        inherit (v) option value;
        settings = if p.present then p.value else { };
      }) variants result.parts;
    };

  # `a` and `b` merged as the program merges them: the attributes of both, two
  # attribute sets merged again, two lists one after the other. Another value in both
  # is an error.
  merge =
    let
      mergeAt =
        path: a: b:
        if isSet a && isSet b then
          a // b // lib.mapAttrs (key: _: mergeAt "${path}.${key}" a.${key} b.${key}) (lib.intersectAttrs a b)
        else if lib.isList a && lib.isList b then
          a ++ b
        else
          throw "parts.merge: two values at ${path}.";
    in
    mergeAt "";
}
