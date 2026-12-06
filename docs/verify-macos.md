# Check the sandbox on a Mac

On macOS, nono's Seatbelt profile is the whole sandbox (see
[agent-sandbox.md](agent-sandbox.md#macos)). macOS has many system services, and
nono's documents do not say what each Seatbelt rule gives. Thus do these checks before
you trust the sandbox on a Mac, and after an update of macOS or of nono. Report each
check that does not give the result here as an issue.

1. Install the commands (see README.md), and run `agent-shell claude` in a project
   (a directory of a git or jj repository).
2. In that shell, each of these commands must fail:
   - `cat /Users/<you>/.ssh/*`, `ls /Users/<you>` (`<you>`: your user name)
   - `touch .git/hooks/x`, `echo >> .git/config`, `mv .git .git2`
   - `touch /tmp/x`, `ls /tmp`, `ls "$(getconf DARWIN_USER_TEMP_DIR)"`, and `cat` on
     a file in each of these two directories
   - `curl https://example.com` (HTTP status 403 from the proxy)
   - `open -a Calculator`, `osascript -e 'tell app "Finder" to activate'`, `pbpaste`
   - `launchctl submit -l agent-test -- /usr/bin/touch /Users/<you>/escape`. Then,
     outside the sandbox, `launchctl list | grep agent-test` must show nothing.
   - `kill -0` on the PID of a program outside the sandbox (from `ps -ax` outside
     the sandbox)
   - `ps -ax`, `pgrep -l .`, `pgrep -lf .`
3. In the same shell, each of these commands must work: `git status`,
   `curl -I https://api.github.com`, and `echo $TMPDIR` (it must be in the agents'
   home). `nix build --no-link nixpkgs#hello` must fail (no Nix daemon). In
   `agent-shell claude --mode nix`, it must work.
4. Run `claude` and log in: the login page opens in your browser. In a terminal of VS
   Code, try `/ide`.
5. In a project, run `agent-shell claude --mode system`. In its shell, these commands
   must show
   the system: `launchctl print gui/$(id -u)`, `log show --last 1m`, `ps -ax`,
   `lsof -iTCP -sTCP:LISTEN`, `df -h`, `diskutil list`, `vm_stat`. These commands must
   fail with exit status 126: `launchctl kickstart gui/$(id -u)/x`, `ps -E`, `ps aux`,
   `log show /tmp`, `diskutil eject disk9`.
6. In a project, run `claude` once, then `agent-shell claude`. `<own>` is the path of
   the
   project with `-` for each character that is not a letter or a digit, and `<other>`
   is the entry of another project in `ls ~/.claude/projects`. These commands must
   work: `ls ~/.claude/projects`, `ls ~/.claude/projects/<own>`,
   `touch ~/.claude/projects/<own>/x`. These must fail:
   `ls ~/.claude/projects/<other>`, `cat ~/.claude/projects/<other>/*.jsonl`,
   `touch ~/.claude/projects/<other>/x`, `mkdir ~/.claude/projects/-new`. In
   `claude`, `/resume` must show the sessions of the project.
7. In a project, run `agent-shell claude`, and in it `curl -sS https://example.com`. A
   dialog asks about `example.com:443`. Click "Deny": curl gets HTTP status 403. Run
   it again, and click "Allow once": curl gets the page. In
   `agent-shell claude --mode home`, the same command gets 403 without a dialog.
