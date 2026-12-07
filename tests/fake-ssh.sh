# The ssh of the check git-ssh (git-ssh.nix), in place of OpenSSH's. It adds its
# arguments to the file $FAKE_SSH_ARGS, one on each line. Then it runs the command for
# the server, `git-upload-pack '<path>'`, on the bare repository <path> in
# $FAKE_SSH_REPOS. It fails for each other command.
printf '%s\n' "$@" >>"$FAKE_SSH_ARGS"
command=${!#}
prefix="git-upload-pack '"
if [[ "$command" != "$prefix"*"'" ]]; then
  echo "fake ssh: not a fetch: $command" >&2
  exit 1
fi
path=${command#"$prefix"}
path=${path%"'"}
exec git-upload-pack "$FAKE_SSH_REPOS/${path#/}"
