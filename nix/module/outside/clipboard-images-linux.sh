# Outside the sandbox, Linux: agent-clipboard-images (`clipboardImages` in
# sandbox.nix).
# socat runs it for each request of the agent's wl-paste (wl-paste.sh) or xclip
# (xclip.sh). It reads one line: `list`, or an image type. For `list`, it writes the
# image types that the clipboard has. For an image type, it writes the image, if the
# clipboard has that type. It never writes the text or the other types of the
# clipboard.
# socat sends its error output to the agent too (`EXEC:...,stderr`), thus all errors
# go to /dev/null. When it writes nothing, the agent's command fails.

IFS= read -r request || exit 0

# The image types that Claude Code reads.
types=$(wl-paste --list-types 2>/dev/null | grep -xE 'image/(png|jpeg|jpg|webp|gif|bmp)') || exit 0

if [ "$request" = list ]; then
  printf '%s\n' "$types"
elif printf '%s\n' "$types" | grep -qxF -- "$request"; then
  exec wl-paste --no-newline --type "$request" 2>/dev/null
fi
