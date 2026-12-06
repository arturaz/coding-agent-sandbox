# macOS: asks the user with a list in a dialog (approvals.nix). Arguments: the seconds
# that it waits, the title, the text. Prints the word of the choice (`DirDialogAnswer`
# in agent-dir-approve). "Deny" is the default choice, and Cancel denies. Without an
# answer in time, it prints `deny`.
seconds=$1
title=$2
text=$3

answer=$(timeout "$seconds" /usr/bin/osascript \
  -e 'on run argv' \
  -e 'set choices to {"Deny", "Always deny", "Allow next session", "Allow for this project", "Always allow"}' \
  -e 'choose from list choices with title (item 1 of argv) with prompt (item 2 of argv) default items {"Deny"} OK button name "Answer" cancel button name "Cancel"' \
  -e 'end run' \
  "$title" "$text" 2>/dev/null || true)

case "$answer" in
  "Always deny") echo deny-always ;;
  "Allow next session") echo allow-once ;;
  "Allow for this project") echo allow-project ;;
  "Always allow") echo allow-always ;;
  *) echo deny ;;
esac
