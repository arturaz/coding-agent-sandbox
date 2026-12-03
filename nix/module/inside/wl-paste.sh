# In the sandbox, Linux: the agent's wl-paste (`clipboardImages` in sandbox.nix). It
# knows only the two commands with which Claude Code reads an image: `wl-paste
# --list-types` and `wl-paste --type image/<type>`. It sends the request to
# agent-clipboard-images outside the sandbox (clipboard-request.sh), and does not
# check the type. clipboard-images-linux.sh gives only images. The agent can write
# to the socket without this script, thus the filter must be outside the sandbox.

if [ "$#" -eq 1 ] && [ "$1" = "--list-types" ]; then
  request=list
elif [ "$#" -eq 2 ] && { [ "$1" = "--type" ] || [ "$1" = "-t" ]; }; then
  request=$2
else
  echo "wl-paste: in the sandbox, only 'wl-paste --list-types' and 'wl-paste --type image/<type>' work. They give only images." >&2
  exit 1
fi

# A file, not a variable: an image has bytes that a variable cannot hold.
answer=$(mktemp)
trap 'rm -f "$answer"' EXIT
if ! clipboard_request "$request" "$answer"; then
  echo "wl-paste: the clipboard has no image of this type." >&2
  exit 1
fi
cat "$answer"
