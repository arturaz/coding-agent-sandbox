# The flake (flake.nix) for Nix without flakes, through flake-compat:
# `(import (fetchTarball "https://github.com/arturaz/coding-agent-sandbox/archive/main.tar.gz")).homeManagerModules.default`.
let
  lock = builtins.fromJSON (builtins.readFile ./flake.lock);
  compat = lock.nodes.flake-compat.locked;

  # In a git clone, flake-compat gets the tracked files with `builtins.fetchGit`.
  # Determinate Nix and Lix refuse a shallow clone (`git clone --depth 1`, also
  # actions/checkout) without `shallow = true`, and flake-compat does not give it. Thus
  # this file does the same fetch with `shallow = true`. A tree without `.git` (the
  # tarball above) goes to flake-compat as it is.
  src =
    if builtins.pathExists ./.git then
      builtins.fetchGit {
        url = toString ./.;
        shallow = true;
      }
    else
      ./.;
in
(import (fetchTarball {
  url = "https://github.com/edolstra/flake-compat/archive/${compat.rev}.tar.gz";
  sha256 = compat.narHash;
}) { inherit src; }).defaultNix
