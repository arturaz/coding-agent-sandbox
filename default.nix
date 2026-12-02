# The flake (flake.nix) for Nix without flakes, through flake-compat:
# `(import (fetchTarball "https://github.com/Ace-Waves/coding-agent-sandbox/archive/main.tar.gz")).homeManagerModules.default`.
let
  lock = builtins.fromJSON (builtins.readFile ./flake.lock);
  compat = lock.nodes.flake-compat.locked;
in
(import (fetchTarball {
  url = "https://github.com/edolstra/flake-compat/archive/${compat.rev}.tar.gz";
  sha256 = compat.narHash;
}) { src = ./.; }).defaultNix
