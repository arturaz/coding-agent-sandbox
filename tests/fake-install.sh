# The install sandbox of the fake agent of vm.nix: `install [<version>]` writes the
# agent's program and its package.json (version 1.0 by default) into ~/.local, as npm
# would. `versions` shows the installed version, then 2.0.
case "${1:-}" in
  install)
    mkdir -p ~/.local/bin ~/.local/lib/node_modules/fake
    printf '{"version": "%s"}\n' "${2:-1.0}" > ~/.local/lib/node_modules/fake/package.json
    printf '#!/bin/sh\n' > ~/.local/bin/fake
    chmod +x ~/.local/bin/fake
    ;;
  versions)
    sed -n 's/.*"version": "\([^"]*\)".*/\1/p' ~/.local/lib/node_modules/fake/package.json
    echo 2.0
    ;;
  *) exit 2 ;;
esac
