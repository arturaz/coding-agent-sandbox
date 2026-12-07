# Linux: asks the user about a command on a remote host, with a notification that has
# buttons (approvals.nix). Arguments: the seconds that it waits, the title, the text.
# Prints the word of the button (`SshAnswer` in agent-host-command). Without a
# notification server, or without an answer, it prints `deny`.
seconds=$1
title=$2
# The text has the agent's command. Notification servers show some HTML in the text
# (links, images), thus it is escaped. The title is plain text.
text=$(printf '%s' "$3" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g')

answer=$(timeout "$seconds" notify-send --app-name=agent-sandbox --urgency=critical --wait \
  --action=deny="Deny" --action=deny-session="Deny for this session" --action=deny-always="Always deny" \
  --action=allow-once="Allow once" --action=allow-session="Allow for this session" \
  --action=allow-always="Always allow" \
  "$title" "$text" 2>/dev/null || true)

case "$answer" in
  deny-session | deny-always | allow-once | allow-session | allow-always) echo "$answer" ;;
  *) echo deny ;;
esac
