# The status line of Claude Code and agy (`statusLine` in agents.nix). It shows the
# sandbox mode and the profile of the session. It then shows the model, the directory
# and the used context. It also writes the session ID to `$AGENT_SANDBOX_SESSION_FILE`
# so the wrapper can print a resume command after exit. The agent gives the session as
# JSON on stdin. The command that starts the agent sets AGENT_SANDBOX_MODE and
# AGENT_SANDBOX_PROFILE (sandbox.nix). Without AGENT_SANDBOX_MODE, another command
# started the agent.
output=$(jq -r '
  def red: "\u001b[1;31m\(.)\u001b[0m";
  def yellow: "\u001b[1;33m\(.)\u001b[0m";
  def green: "\u001b[1;32m\(.)\u001b[0m";

  ($ENV.AGENT_SANDBOX_MODE // "") as $mode
  | ($ENV.AGENT_SANDBOX_PROFILE // "") as $profile
  | (
    if $mode == "" then "no agent-sandbox" | red
    elif $mode == "unsandboxed" then "UNSANDBOXED" | red
    elif $mode == "external" then "externally sandboxed" | yellow
    elif $mode == "sandbox" then "sandbox" | green
    else "sandbox: \($mode)" | yellow
    end
  ) as $sandbox
  | (
    [.conversation_id, .session_id]
    | map(select(type == "string" and length > 0))
    | first // ""
    | gsub("[\\r\\n]+"; "")
  ) as $session_id
  | [
    $sandbox,
    (if $profile == "" then empty else "profile: \($profile)" end),
    (.model.display_name // empty),
    ((.workspace.current_dir // .cwd // "") | split("/") | map(select(. != "")) | last // empty),
    (.context_window.used_percentage // empty | "context: \(floor)%")
  ]
  | map(gsub("[\\r\\n]+"; " "))
  | join(" | ") as $line
  | "\($session_id)\n\($line)"
')

{
  IFS= read -r session_id || true
  IFS= read -r line || true
} <<EOF
$output
EOF

if [ -n "${AGENT_SANDBOX_SESSION_FILE:-}" ] && [ -n "$session_id" ]; then
  printf '%s\n' "$session_id" > "$AGENT_SANDBOX_SESSION_FILE" 2>/dev/null || true
fi

printf '%s\n' "$line"
