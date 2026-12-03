# Linux: asks for the paths that "Always allow" covers, in a window with a text field
# (zenity, approvals.nix). Arguments: the seconds that it waits, the title, the text,
# the path to start with. Prints the text of the field. Cancel, a closed window or no
# answer in time print nothing.
seconds=$1
title=$2
# zenity shows Pango markup in the text, thus it is escaped.
text=$(printf '%s' "$3" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g')
start=$4

timeout "$seconds" zenity --entry --width=700 --title="$title" --text="$text" \
  --entry-text="$start" --ok-label="Always allow" 2>/dev/null || true
