# The install sandbox's command for agy (self-updating.nix, `install`):
# - `install`: installs the latest release with Google's installer. Its manifest has
#   only the latest release, thus a version argument does nothing.
# - `versions`: shows the installed version, then the latest one.
installer="https://antigravity.google/cli/install.sh"
manifests="https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests"
binary="$HOME/.local/bin/agy"

# The platform's name in the manifests, as install.sh finds it.
platform() {
  local os arch
  case "$(uname -s)" in
    Darwin) os=darwin ;;
    *) os=linux ;;
  esac
  case "$(uname -m)" in
    arm64 | aarch64) arch=arm64 ;;
    *) arch=amd64 ;;
  esac
  if [ "$os" = linux ] && { [ -f /lib/libc.musl-x86_64.so.1 ] || [ -f /lib/libc.musl-aarch64.so.1 ]; }; then
    echo "linux_${arch}_musl"
  else
    echo "${os}_${arch}"
  fi
}

case "${1:-}" in
  install)
    # install.sh refuses to replace the binary. Thus the old one moves aside, and
    # comes back when the install fails.
    if [ -e "$binary" ]; then mv "$binary" "$binary.old"; fi
    if curl -fsSL "$installer" | bash; then
      rm -f "$binary.old"
    else
      if [ -e "$binary.old" ]; then mv "$binary.old" "$binary"; fi
      exit 1
    fi
    ;;
  versions)
    "$binary" --version
    curl -fsSL "$manifests/$(platform).json" | sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p'
    ;;
  *)
    echo "Usage: agy-install install | versions" >&2
    exit 2
    ;;
esac
