# Inside-sandbox client (`agent-request-dir`) that asks the user to allow
# read-only or read-write access to a directory outside the project.
# Approved access takes effect when the next session starts.
usage() {
  cat <<'EOF'
Usage: agent-request-dir <ro|rw> <dir>

Request read-only (ro) or read-write (rw) access to a directory outside the
project. The user sees an approval dialog outside the sandbox. Approved
access takes effect on the next session start (for example, --resume).
EOF
}

if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
  usage
  exit 0
fi

if [ "$#" -ne 2 ]; then
  usage >&2
  exit 1
fi

mode=$1
dir=$2

case "$mode" in
  ro | rw) ;;
  *)
    echo "agent-request-dir: mode must be ro or rw, not '$mode'." >&2
    exit 1
    ;;
esac

if [ -z "${AGENT_SANDBOX_SOCKETS:-}" ] || [ ! -S "$AGENT_SANDBOX_SOCKETS/$DIR_APPROVAL_SOCKET" ]; then
  echo "agent-request-dir: directory approvals are not available in this sandbox." >&2
  exit 1
fi

case "$dir" in
  /*) path=$dir ;;
  *)
    case "${dir%%/*}" in
      '~') path=$dir ;;
      *) path=$(realpath -m -- "$dir") ;;
    esac
    ;;
esac

printf '%s\0%s\0' "$mode" "$path" | socat -t "$DIR_APPROVAL_WAIT" - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/$DIR_APPROVAL_SOCKET" | {
  if ! IFS= read -r status || [[ ! "$status" =~ ^[0-9]+$ ]]; then
    echo "agent-request-dir: agent-dir-approve did not answer. ${status:-}" >&2
    cat >&2
    exit 1
  fi
  if [ "$status" -eq 0 ]; then
    cat
  else
    cat >&2
  fi
  exit "$status"
}
