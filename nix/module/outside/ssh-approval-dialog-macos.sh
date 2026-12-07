# macOS: asks the user about a command on a remote host, with a list in a dialog
# (approvals.nix): a dialog with buttons has at most three. Arguments: the seconds that
# it waits, the title, the text. Prints the word of the choice (`SshAnswer` in
# agent-host-command). "Deny" is the default choice, and Cancel denies. Without an
# answer in time, it prints `deny`.
seconds=$1
title=$2
text=$3

answer=$(timeout "$seconds" /usr/bin/osascript \
  -e 'on run argv' \
  -e 'set choices to {"Deny", "Deny for this session", "Always deny", "Allow once", "Allow for this session", "Always allow"}' \
  -e 'choose from list choices with title (item 1 of argv) with prompt (item 2 of argv) default items {"Deny"} OK button name "Answer" cancel button name "Cancel"' \
  -e 'end run' \
  "$title" "$text" 2>/dev/null || true)

case "$answer" in
  "Deny for this session") echo deny-session ;;
  "Always deny") echo deny-always ;;
  "Allow once") echo allow-once ;;
  "Allow for this session") echo allow-session ;;
  "Always allow") echo allow-always ;;
  *) echo deny ;;
esac
