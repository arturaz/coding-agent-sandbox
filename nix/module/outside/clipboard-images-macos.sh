# Outside the sandbox, macOS: agent-clipboard-images (`clipboardImages` in
# sandbox.nix). socat runs it for each request of the agent's osascript
# (osascript.sh). It reads one line: `list`, or an image type. It gives only
# `image/png`, from pngpaste, which converts each image of the clipboard to PNG. For
# `list`, it writes `image/png` if the clipboard has an image. It never writes the
# text of the clipboard.
# socat sends its error output to the agent too (`EXEC:...,stderr`), thus all errors
# go to /dev/null. When it writes nothing, the agent's command fails.

IFS= read -r request || exit 0

case "$request" in
  list) pngpaste - >/dev/null 2>&1 && echo image/png ;;
  image/png) exec pngpaste - 2>/dev/null ;;
esac
