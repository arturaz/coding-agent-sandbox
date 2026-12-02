# macOS: asks the user with a dialog (approvals.nix). Arguments: the seconds that it
# waits, the title, the text. Prints `deny`, `once` or `session`. "Deny" is the
# default button: Return denies. Without an answer, it prints `deny`.
seconds=$1
title=$2
text=$3

answer=$(/usr/bin/osascript \
  -e 'on run argv' \
  -e 'display dialog (item 3 of argv) with title (item 2 of argv) buttons {"Deny", "Allow once", "Allow for this session"} default button "Deny" cancel button "Deny" with icon caution giving up after ((item 1 of argv) as integer)' \
  -e 'end run' \
  "$seconds" "$title" "$text" 2>/dev/null || true)

case "$answer" in
  *"button returned:Allow once"*) echo once ;;
  *"button returned:Allow for this session"*) echo session ;;
  *) echo deny ;;
esac
