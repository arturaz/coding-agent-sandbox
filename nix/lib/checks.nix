# Checks of a function's arguments at evaluation time. Nix does not check the type of a
# function's argument, and a wrong value often goes through without an error (into JSON,
# a unit file, or a name).
#
#   assert checkArgs "myFunction" { name = check.text; } args;
{ lib }:
rec {
  # Each check has `what` (for the message) and `ok` (the test). A check can also have
  # `why`: what is wrong with a value that fails, for the message (else `describe`).
  check = rec {
    text = {
      what = "a string";
      ok = lib.isString;
    };

    number = {
      what = "a number";
      ok = v: lib.isInt v || lib.isFloat v;
    };

    bool = {
      what = "a bool";
      ok = lib.isBool;
    };

    attrs = {
      what = "an attribute set";
      ok = lib.isAttrs;
    };

    list = {
      what = "a list";
      ok = lib.isList;
    };

    positive = {
      what = "an integer from 1";
      ok = v: lib.isInt v && v >= 1;
    };

    between = min: max: {
      what = "an integer from ${toString min} to ${toString max}";
      ok = v: lib.isInt v && v >= min && v <= max;
    };

    # A string that the regular expression matches from start to end.
    matching = what: regex: {
      inherit what;
      ok = v: lib.isString v && builtins.match regex v != null;
    };

    oneOf = values: {
      what = "one of ${lib.concatMapStringsSep ", " builtins.toJSON values}";
      ok = v: lib.elem v values;
    };

    nullOr = c: {
      what = "${c.what} or null";
      ok = v: v == null || c.ok v;
    };

    either = a: b: {
      what = "${a.what} or ${b.what}";
      ok = v: a.ok v || b.ok v;
    };

    listOf = c: {
      what = "a list, each item ${c.what}";
      ok = v: lib.isList v && lib.all c.ok v;

      why =
        v:
        if lib.isList v then
          let
            i = lib.lists.findFirstIndex (item: !c.ok item) null v;
          in
          "item ${toString i}: ${explain c (lib.elemAt v i)}"
        else
          describe v;
    };

    attrsOf = c: {
      what = "an attribute set, each value ${c.what}";
      ok = v: lib.isAttrs v && lib.all c.ok (lib.attrValues v);

      why =
        v:
        if lib.isAttrs v then
          let
            name = lib.findFirst (name: !c.ok v.${name}) null (lib.attrNames v);
          in
          "`${name}`: ${explain c v.${name}}"
        else
          describe v;
    };

    # An attribute set with all of these fields and no other fields.
    record = fields: {
      what = "an attribute set with only ${
        lib.concatStringsSep ", " (lib.mapAttrsToList (name: c: "`${name}` (${c.what})") fields)
      }";

      ok =
        v:
        lib.isAttrs v
        && lib.attrNames v == lib.attrNames fields
        && lib.all (name: fields.${name}.ok v.${name}) (lib.attrNames fields);
    };

    # A Linux user or group name that useradd accepts, which is also a good systemd unit name.
    userName = matching "a user name (a lowercase letter or _, then lowercase letters, digits, _ or -, at most 32 characters)" "[a-z_][a-z0-9_-]{0,31}";

    # A systemd unit name without its suffix (".service").
    unitName = matching "a unit name (letters, digits, :, _, . or -)" "[a-zA-Z0-9:_.-]+";

    # A package that `lib.getExe` can use without a warning.
    program = {
      what = "a package with `meta.mainProgram`";
      ok = v: lib.isDerivation v && v ? meta.mainProgram;
    };
  };

  # A value's type, and the value if it is short, for a message.
  describe =
    v:
    let
      type = builtins.typeOf v;
    in
    if
      lib.elem type [
        "bool"
        "int"
        "float"
        "string"
      ]
    then
      "${type} ${builtins.toJSON v}"
    else
      type;

  # What is wrong with `v`, a value that fails the check `c`.
  explain = c: v: (c.why or describe) v;

  # A message for each value in `values` that fails the check in `checks` with the same
  # name. It does not check a value that has no check. `what` names the caller.
  problems =
    what: checks: values:
    lib.concatLists (
      lib.mapAttrsToList (
        name: c:
        lib.optional (
          !c.ok values.${name}
        ) "${what}: `${name}` must be ${c.what}, not ${explain c values.${name}}."
      ) (lib.intersectAttrs values checks)
    );

  # True, else evaluation stops with the messages of `problems`.
  checkArgs =
    what: checks: values:
    let
      found = problems what checks values;
    in
    lib.assertMsg (found == [ ]) (lib.concatStringsSep "\n" found);

  # The same checks as NixOS `assertions`, for a function that makes a module. Use this
  # instead of `checkArgs` there: an `assert` on a value from `config` (a script, a
  # path) before the module's attributes causes an infinite recursion. NixOS checks
  # `assertions` after the configuration is complete.
  #
  #   lib.mkMerge [ { assertions = checks.assertions "myModule" { ... } args; } ... ]
  assertions =
    what: checks: values:
    map (message: {
      assertion = false;
      inherit message;
    }) (problems what checks values);
}
