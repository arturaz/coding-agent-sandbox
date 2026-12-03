# In the sandbox: the part of the agent's clipboard commands (wl-paste.sh, xclip.sh,
# osascript.sh) that asks agent-clipboard-images outside the sandbox
# (clipboard-images-linux.sh, clipboard-images-macos.sh). `clipboardImages` in
# sandbox.nix.
# CLIPBOARD_SOCKET: the socket's name in `$AGENT_SANDBOX_SOCKETS`.
# CLIPBOARD_WAIT: how long socat waits for the answer, in seconds.

# Sends the request $1 (`list`, or an image type), and writes the answer to the file
# $2. Fails when the answer is empty: the clipboard has no image of this type.
clipboard_request() {
  printf '%s\n' "$1" | socat -t "$CLIPBOARD_WAIT" - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/$CLIPBOARD_SOCKET" >"$2"
  [ -s "$2" ]
}

# Sends the request $1 (`list`, or an image type), and writes the answer to stdout.
# Fails with $2 as the command name when the clipboard has no image of this type.
clipboard_print() {
  # A file, not a variable: an image has bytes that a variable cannot hold.
  answer=$(mktemp)
  trap 'rm -f "$answer"' EXIT
  if ! clipboard_request "$1" "$answer"; then
    echo "$2: the clipboard has no image of this type." >&2
    exit 1
  fi
  cat "$answer"
}
