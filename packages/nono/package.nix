# nono (the agents' sandbox, nix/module/) with encoded-slash.patch (license:
# Apache-2.0, as nono's). This is the package of the flake's nixpkgs (nixos-unstable),
# and it updates with it.
#
# nono's proxy refuses each path with an encoded `/` or `.` (`%2f`, `%2e`) on a domain
# with request rules, also where all rules for the method allow every path (`/**`).
# npm requests each scoped package so (`/@scope%2fname`). Thus without the patch, npm
# cannot install Claude Code, Codex or `@types/...` in the sandbox. The patch refuses
# such a path only where a rule for the method decides by the path. Upstream:
# https://github.com/nolabs-ai/nono/issues/1956. See docs/agent-sandbox.md.
#
# When the patch does not apply to a new release, see if nono fixed the issue. Then
# delete this package. Else update the patch.
{ nono }:

nono.overrideAttrs (old: {
  patches = old.patches or [ ] ++ [ ./encoded-slash.patch ];

  # nixpkgs' tests are off (too many need skips). Run only the tests of the proxy's
  # rules, which the patch changes.
  doCheck = true;
  cargoTestFlags = [
    "--package"
    "nono-proxy"
    "--lib"
  ];
  checkFlags = [ "config::tests::" ];

  # update-packages (flake.nix) must not update nixpkgs' file.
  passthru = removeAttrs old.passthru [ "updateScript" ];
})
