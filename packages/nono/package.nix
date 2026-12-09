# nono (the agents' sandbox, nix/module/) with fallback-route.patch (license:
# Apache-2.0, as nono's). This is the package of the flake's nixpkgs (nixos-unstable),
# and it updates with it.
#
# fallback-route.patch makes an `allow_domain` entry with the domain `*` a fallback:
# its endpoint policy applies only to the hosts that no other entry lists. Without the
# patch, it applies to all hosts, also the listed ones, and an approved request to
# another host fails nono's upstream check. The patch also keeps `*` out of the list
# of plain hosts. The sandbox uses it to ask about each request to a domain that is
# not listed, with its method and path.
#
# When a patch does not apply to a new release, see if nono fixed the issue. Then
# delete the patch (and this package, without patches). Else update the patch.
{ nono }:

nono.overrideAttrs (old: {
  patches = old.patches or [ ] ++ [
    ./fallback-route.patch
  ];

  # nixpkgs' tests are off (too many need skips). Run only the tests of the proxy's
  # rules and routes, which the patch touches.
  doCheck = true;
  cargoTestFlags = [
    "--package"
    "nono-proxy"
    "--lib"
  ];
  checkFlags = [
    "config::tests::"
    "route::tests::"
  ];

  # update-packages (flake.nix) must not update nixpkgs' file.
  passthru = removeAttrs old.passthru [ "updateScript" ];
})
