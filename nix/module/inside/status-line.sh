# The status line of Claude Code and agy (`statusLine` in agents.nix). It shows the
# sandbox mode and the profile of the session. It then shows the model, the directory
# and the used context. The agent gives the session as JSON on stdin. The command that
# starts the agent sets AGENT_SANDBOX_MODE and AGENT_SANDBOX_PROFILE (sandbox.nix).
# Without AGENT_SANDBOX_MODE, another command started the agent.
jq -r '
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
  | [
    $sandbox,
    (if $profile == "" then empty else "profile: \($profile)" end),
    (.model.display_name // empty),
    ((.workspace.current_dir // .cwd // "") | split("/") | map(select(. != "")) | last // empty),
    (.context_window.used_percentage // empty | "context: \(floor)%")
  ]
  | map(gsub("[\\r\\n]+"; " "))
  | join(" | ")
'
