# The check git-ssh (git-ssh.nix): git fetches through agent-git-ssh (GIT_SSH_COMMAND)
# and agent-git-ssh-host, as in the sandbox, but without the sandbox. The ssh of the
# check (fake-ssh.sh) serves local bare repositories. git can fetch the listed
# repository. It cannot fetch another repository, push, or use another user or port.
# Then each request of $REFUSED gets `ERR`, and each request of $ALLOWED gets `OK`.
# RECEIVER, CLIENT: agent-git-ssh-host, agent-git-ssh. SOCKET: the socket's name.
# ANSWER_WAIT: socat's `-t`, as agent-sandbox gives it.

# Fails with the message $1.
die() {
  echo "git-ssh check: $1" >&2
  exit 1
}

# Runs the command after $1, which must fail with $1 in its stderr.
refused() {
  local expected=$1
  shift
  if "$@" 2>err; then
    die "\`$*\` did not fail."
  fi
  grep -qF -- "$expected" err || die "\`$*\` failed without '$expected': $(cat err)"
}

export HOME=$PWD/home
export FAKE_SSH_ARGS=$PWD/ssh-args
export FAKE_SSH_REPOS=$PWD/repos
export AGENT_SANDBOX_SOCKETS=$PWD/sockets
mkdir -p "$HOME" "$AGENT_SANDBOX_SOCKETS"
git config --global user.name check
git config --global user.email check@example.com
git config --global init.defaultBranch main
git config --global protocol.version 2

git init -q --bare repos/owner/repo.git
git init -q --bare repos/owner/other.git
git init -q work
echo listed >work/file
git -C work add file
git -C work commit -qm listed
git -C work push -q "$FAKE_SSH_REPOS/owner/repo.git" main
git -C work push -q "$FAKE_SSH_REPOS/owner/other.git" main

socat -lf /dev/null -t "$ANSWER_WAIT" UNIX-LISTEN:"$AGENT_SANDBOX_SOCKETS/$SOCKET",fork,unlink-early EXEC:"$RECEIVER" &
for _ in $(seq 100); do
  [ -S "$AGENT_SANDBOX_SOCKETS/$SOCKET" ] && break
  sleep 0.1
done

export GIT_SSH_COMMAND=$CLIENT
export GIT_SSH_VARIANT=ssh

# The two forms of the URL.
git clone -q ssh://git@example.com/owner/repo.git by-url
git clone -q git@example.com:owner/repo.git scp-like
[ "$(cat by-url/file)" = listed ] || die "the clone by URL does not have the file."
[ "$(cat scp-like/file)" = listed ] || die "the scp-like clone does not have the file."
git -C by-url fetch -q origin

refused "is not in programs.agent-sandbox.gitReadOnlyRepos" git clone -q ssh://git@example.com/owner/other.git other
refused "the user for example.com/owner/repo.git is git" git clone -q ssh://root@example.com/owner/repo.git root
refused "the port for example.com/owner/repo.git is 22" git clone -q ssh://git@example.com:2222/owner/repo.git port
echo changed >by-url/file
git -C by-url commit -qam changed
refused "git-receive-pack" git -C by-url push -q origin main

# ssh got its safe options, and only the command of a fetch.
for option in BatchMode=yes ForwardAgent=no ClearAllForwardings=yes PermitLocalCommand=no StrictHostKeyChecking=yes; do
  grep -qx -- "$option" "$FAKE_SSH_ARGS" || die "ssh did not get -o $option."
done
if grep -q receive-pack "$FAKE_SSH_ARGS"; then
  die "ssh got git-receive-pack."
fi

# Sends the request $1 (a JSON line) to agent-git-ssh-host and prints the first line
# of its answer.
answer() {
  printf '%s\n' "$1" | socat -t 5 - UNIX-CONNECT:"$AGENT_SANDBOX_SOCKETS/$SOCKET" | head -n 1
}

while IFS= read -r request; do
  [[ "$(answer "$request")" == "ERR "* ]] || die "agent-git-ssh-host did not refuse $request."
done <"$REFUSED"

while IFS= read -r request; do
  [ "$(answer "$request")" = OK ] || die "agent-git-ssh-host refused $request."
done <"$ALLOWED"

touch "$out"
