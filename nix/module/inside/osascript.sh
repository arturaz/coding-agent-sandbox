# In the sandbox, macOS: the agent's osascript (`clipboardImages` in sandbox.nix). It
# knows only the two scripts with which Claude Code reads an image, word for word. It
# runs no other AppleScript. When Claude Code changes these scripts, the paste fails
# until this file has the new ones. It sends the request to agent-clipboard-images
# outside the sandbox (clipboard-request.sh). clipboard-images-macos.sh gives only a
# PNG image. The agent can write to the socket without this script, thus the filter
# must be outside the sandbox.

check="the clipboard as «class PNGf»"
read="set png_data to (the clipboard as «class PNGf»)"
open_prefix='set fp to open for access POSIX file "'
open_suffix='" with write permission'

refuse() {
  echo "osascript: in the sandbox, osascript only reads a PNG image of the clipboard for Claude Code." >&2
  exit 1
}

answer=$(mktemp)
trap 'rm -f "$answer"' EXIT

# Claude Code's check: is there an image? Only the exit status counts.
if [ "$#" -eq 2 ] && [ "$1" = "-e" ] && [ "$2" = "$check" ]; then
  clipboard_request image/png "$answer"
  exit
fi

# Claude Code's save: the image into a file.
if [ "$#" -ne 8 ] || [ "$1" != "-e" ] || [ "$2" != "$read" ] || [ "$3" != "-e" ] ||
  [ "$5" != "-e" ] || [ "$6" != "write png_data to fp" ] ||
  [ "$7" != "-e" ] || [ "$8" != "close access fp" ]; then
  refuse
fi
open=$4
case "$open" in
  "$open_prefix"*"$open_suffix") ;;
  *) refuse ;;
esac
path=${open#"$open_prefix"}
path=${path%"$open_suffix"}

# Claude Code escapes `\` and `"` in the path for AppleScript. Such a path is refused:
# its name is not of Claude Code.
case "$path" in
  *\\* | *\"* | "") refuse ;;
esac

if ! clipboard_request image/png "$answer"; then
  echo "osascript: the clipboard has no image." >&2
  exit 1
fi
cp "$answer" "$path"
