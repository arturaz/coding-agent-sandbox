# In the sandbox: the part of the agent's clipboard commands (wl-paste.sh,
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
