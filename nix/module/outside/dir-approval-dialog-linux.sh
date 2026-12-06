# Linux: asks the user with a notification that has buttons (approvals.nix).
# Arguments: the seconds that it waits, the title, the text. Prints the word of the
# button (`DirDialogAnswer` in agent-dir-approve). Without a notification server, or
# without an answer, it prints `deny`.
seconds=$1
title=$2
# Notification servers show some HTML in the text, thus it is escaped.
text=$(printf '%s' "$3" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g')

answer=$(timeout "$seconds" notify-send --app-name=agent-sandbox --urgency=critical --wait \
  --action=deny="Deny" \
  --action=deny-always="Always deny" \
  --action=allow-once="Allow next session" \
  --action=allow-project="Allow for this project" \
  --action=allow-always="Always allow" \
  "$title" "$text" 2>/dev/null || true)

case "$answer" in
  deny-always | allow-once | allow-project | allow-always) echo "$answer" ;;
  *) echo deny ;;
esac
