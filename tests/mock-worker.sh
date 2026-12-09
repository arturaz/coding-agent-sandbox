# A worker agent for vm.nix (`programs.agent-sandbox.workers.mock`). It reads the prompt
# on its input, and writes what it got into .mock-worker/ of its directory: the
# directory, the arguments, the prompt, the variables of agent-sandbox, and whether
# agent-worker is on its PATH. Then it writes Claude Code's stream-json: a new session,
# or the session of `--resume`. A prompt with SLEEP makes it wait, for a cancel.
set -u
prompt=$(cat)
session=99999999-0000-0000-0000-000000000001
next=false
for arg in "$@"; do
  if [ "$next" = true ]; then
    session=$arg
    next=false
  fi
  if [ "$arg" = --resume ]; then
    next=true
  fi
done

dir=.mock-worker
mkdir -p "$dir"
run=$(($(find "$dir" -name 'prompt-*' | wc -l) + 1))
pwd > "$dir/cwd-$run"
printf '%s\n' "$*" > "$dir/args-$run"
printf '%s\n' "$prompt" > "$dir/prompt-$run"
env | grep -E '^AGENT_SANDBOX_(WORKER|WORKER_SESSION|SOCKETS|PROJECT|FLAGS)=' > "$dir/env-$run" || true
command -v agent-worker > "$dir/agent-worker-$run" || true

case "$prompt" in
  *SLEEP*) sleep 600 ;;
esac

printf '{"type":"system","subtype":"init","session_id":"%s"}\n' "$session"
printf '{"type":"result","subtype":"success","is_error":false,"num_turns":2,"result":"run %s done","session_id":"%s"}\n' "$run" "$session"
