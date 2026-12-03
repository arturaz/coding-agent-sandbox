# Linux: asks the user with a notification that has buttons (approvals.nix).
# Arguments: the seconds that it waits, the title, the text. Prints `deny`, `once` or
# `session`. Without a notification server, or without an answer, it prints `deny`.
seconds=$1
title=$2
text=$3

answer=$(timeout "$seconds" notify-send --app-name=agent-sandbox --urgency=critical --wait \
  --action=deny=Deny --action=once="Allow once" --action=session="Allow for this session" \
  "$title" "$text" 2>/dev/null || true)

case "$answer" in
  once | session) echo "$answer" ;;
  *) echo deny ;;
esac
