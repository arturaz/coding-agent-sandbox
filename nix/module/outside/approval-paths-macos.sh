# macOS: asks for the paths that "Always allow" covers, in a dialog with a text field
# (osascript, approvals.nix). Arguments: the seconds that it waits, the title, the
# text, the path to start with. Prints the text of the field. Cancel or no answer in
# time print nothing.
seconds=$1
title=$2
text=$3
start=$4

/usr/bin/osascript \
  -e 'on run argv' \
  -e 'set answer to display dialog (item 3 of argv) with title (item 2 of argv) default answer (item 4 of argv) buttons {"Cancel", "Always allow"} default button "Always allow" cancel button "Cancel" giving up after ((item 1 of argv) as integer)' \
  -e 'if gave up of answer then return ""' \
  -e 'return text returned of answer' \
  -e 'end run' \
  "$seconds" "$title" "$text" "$start" 2>/dev/null || true
