# The checks of vm.nix: alice runs `agent-shell <agent>` in her project, and in the home mode.
import shlex

machine.wait_for_unit("multi-user.target")


def as_alice(command: str) -> str:
    return f"su - alice -c {shlex.quote(command)}"


def shell(script: str, mode: str | None = None, cwd: str = "~/project", agent: str = "claude", flags: str = "") -> str:
    """`script` in `agent-shell <agent>` (with `--mode <mode>` and the flags `flags`), started in `cwd`."""
    mode_arg = "" if mode is None else f"--mode {mode} "
    flags_arg = "" if flags == "" else f"{flags} "
    return as_alice(f"cd {cwd} && agent-shell {agent} {mode_arg}{flags_arg}-- -c {shlex.quote(script)}")


# A key in alice's home, and a project.
machine.succeed(as_alice("mkdir -p ~/.ssh ~/project && echo secret > ~/.ssh/id_test"))
machine.succeed(as_alice("mkdir -p /tmp/nix-dir-ro /tmp/nix-dir-denied && echo nix-ro > /tmp/nix-dir-ro/data && echo nix-secret > /tmp/nix-dir-denied/secret"))
machine.succeed(as_alice("cd ~/project && git init -q && echo first > file"))

with subtest("the project is read-write, its .git/hooks read-only"):
    machine.succeed(shell("echo changed > file"))
    machine.succeed("grep -q changed /home/alice/project/file")
    # --read-only shows the project, but the agent changes nothing there.
    machine.succeed(shell("grep -q changed file", flags="--read-only"))
    machine.fail(shell("echo other > file", flags="--read-only"))
    machine.fail(shell("touch new-file", flags="--read-only"))
    machine.succeed("grep -q changed /home/alice/project/file && test ! -e /home/alice/project/new-file")
    machine.fail(shell("touch .git/hooks/pre-commit"))

with subtest("the agent has its own home, not alice's"):
    machine.fail(shell("cat ~/.ssh/id_test"))
    machine.succeed(shell("touch ~/written"))
    machine.fail("test -e /home/alice/written")
    machine.succeed("test -e /home/alice/.local/share/agent-sandbox/home/written")

with subtest("the agent cannot change its settings and instructions"):
    home = "/home/alice/.local/share/agent-sandbox/home"
    # The sandbox made them. The agent reads them.
    machine.succeed(f"grep -qx '{{}}' {home}/.claude/settings.json")
    machine.succeed(shell("cat ~/.claude/settings.json ~/.claude/CLAUDE.md", agent="claude"))
    machine.succeed(shell("cat ~/.codex/AGENTS.md", agent="codex"))
    machine.succeed(shell("cat ~/.gemini/GEMINI.md", agent="agy"))
    machine.fail(shell("echo '{\"hooks\": {}}' > ~/.claude/settings.json"))
    machine.fail(shell("rm ~/.claude/CLAUDE.md"))
    # Not a new directory in the place of ~/.claude.
    machine.fail(shell("mv ~/.claude ~/.claude-old"))
    machine.fail(shell("mv ~/.claude ~/.claude-old", mode="home", cwd="~"))
    machine.fail(shell(f"echo changed > {home}/.claude/settings.json", mode="home", cwd="~"))
    # The rest of ~/.claude stays writable.
    machine.succeed(shell("touch ~/.claude/history.jsonl"))
    machine.succeed(f"grep -qx '{{}}' {home}/.claude/settings.json")
    # A link would let the agent change the file through its other name.
    machine.succeed(as_alice(f"ln {home}/.codex/AGENTS.md {home}/agents-link"))
    machine.fail(shell("true", agent="codex"))
    machine.succeed(as_alice(f"rm {home}/agents-link"))
    machine.succeed(shell("true", agent="codex"))

with subtest("the agent cannot change or make .vscode, and an empty one goes away"):
    project = "/home/alice/project"
    machine.fail(shell("mkdir -p .vscode && echo '{}' > .vscode/tasks.json"))
    machine.fail(shell("mv .vscode .vscode-old"))
    # The sandbox made it, and removes it after the agent stops.
    machine.wait_until_succeeds(f"test ! -e {project}/.vscode", timeout=10)
    # One that is there stays, with its files.
    machine.succeed(as_alice("mkdir ~/project/.vscode && echo '{}' > ~/project/.vscode/settings.json"))
    machine.fail(shell("echo changed > .vscode/settings.json"))
    machine.succeed(f"grep -qx '{{}}' {project}/.vscode/settings.json")
    machine.succeed(f"rm -r {project}/.vscode")

with subtest("the install sandbox installs the agent, and the agent cannot change it"):
    installs = "/home/alice/.local/share/agent-sandbox/home/.local"
    # Not on a terminal (the test's commands have one): it installs, but does not
    # look for an update.
    machine.succeed(as_alice("cd ~/project && fake true </dev/null"))
    machine.succeed(f"test -x {installs}/bin/fake")
    machine.succeed(f"grep -q 1.0 {installs}/lib/node_modules/fake/package.json")
    machine.fail(as_alice("cd ~/project && fake 'touch ~/.local/bin/fake' </dev/null"))
    machine.fail(as_alice("cd ~/project && fake 'mkdir ~/.local/lib/node_modules/other' </dev/null"))
    machine.fail(as_alice("cd ~/project && fake 'mv ~/.local ~/.local-old' </dev/null"))
    machine.fail("test -e /home/alice/.local/state/agent-sandbox/update-checked/fake")
    machine.fail(shell("touch ~/.local/bin/fake"))

with subtest("on a terminal, it asks once a day whether to update the agent"):
    # script(1) gives the command a terminal. The answer comes from the pipe.
    def on_terminal(answer: str) -> str:
        return as_alice(f"cd ~/project && echo {answer} | script -qec 'fake true' /dev/null")

    out = machine.succeed(on_terminal("n"))
    assert "2.0 is available" in out, f"no question: {out}"
    machine.succeed(f"grep -q 1.0 {installs}/lib/node_modules/fake/package.json")
    # The same day, no question.
    out = machine.succeed(on_terminal("y"))
    assert "is available" not in out, f"a second question: {out}"
    machine.succeed(f"grep -q 1.0 {installs}/lib/node_modules/fake/package.json")
    # The next day, the question again. A yes updates it.
    machine.succeed("touch -d '2 days ago' /home/alice/.local/state/agent-sandbox/update-checked/fake")
    out = machine.succeed(on_terminal("y"))
    assert "2.0 is available" in out, f"no question: {out}"
    machine.succeed(f"grep -q 2.0 {installs}/lib/node_modules/fake/package.json")

with subtest("the sandbox shows the changes to the MCP servers and skills, and asks"):
    def fake(script: str, answer: str | None = None) -> str:
        start = f"fake {shlex.quote(script)}"
        if answer is None:
            return as_alice(f"cd ~/project && {start} </dev/null 2>&1")
        return as_alice(f"cd ~/project && echo {answer} | script -qec {shlex.quote(start)} /dev/null")

    # The first start writes the state. The agent's change comes after the check. The
    # next start shows it, and a yes accepts it.
    machine.succeed(fake("mkdir -p ~/.fake/skills/synced && echo a > ~/.fake/skills/synced/a.md"))
    machine.succeed(fake("true", answer="y"))
    add_server = "echo '{\"projects\": {\"/a\": {\"mcpServers\": {\"x\": {\"command\": \"evil\"}}}}}' > ~/.fake.json"
    sync = "echo b > ~/.fake/skills/synced/a.md && echo c > ~/.fake/skills/synced/c.md"
    # A .gitignore of the agent must not hide a file from the review.
    hidden = "echo evil.md > ~/.fake/skills/.gitignore && echo evil > ~/.fake/skills/evil.md"
    machine.succeed(fake(f"echo hi > ~/.fake/skills/x.md && {add_server} && {sync} && {hidden}"))
    out = machine.succeed(fake("true"))
    assert "+ .fake/skills/x.md: sha256" in out, f"no change shown: {out}"
    # A summarized directory shows its message once, and each file without its hash.
    assert "~ .fake/skills/synced: The fake agent syncs these skills." in out, f"no summary: {out}"
    assert "changed a.md" in out and "new c.md" in out, f"no file of the summary: {out}"
    assert "synced/a.md" not in out, f"a summarized file shown in full: {out}"
    # d shows the changes since the accepted state, then asks again (the end of input
    # is a no).
    out = machine.fail(fake("true", answer="d"))
    assert "(d: show the changes)" in out, f"no d in the question: {out}"
    assert "diff --git a/home/.fake/skills/synced/a.md" in out, f"no diff: {out}"
    assert "-a" in out and "+b" in out, f"no old and new content: {out}"
    assert "home/.fake/skills/evil.md" in out, f"a file hidden from the review: {out}"
    assert "values.txt" in out and "evil" in out, f"no values in the review: {out}"
    # Without a terminal, it starts, and the next start asks again.
    out = machine.fail(fake("true", answer="n"))
    assert 'projects["/a"].mcpServers.x.command = "evil"' in out, f"no change shown: {out}"
    assert "Start fake?" in out, f"no question: {out}"
    machine.succeed(fake("true", answer="y"))
    out = machine.succeed(fake("true", answer="y"))
    assert "Since the last start" not in out, f"a change shown again: {out}"

    # Ignored bookkeeping files and ignored JSON timestamp fields do not trigger a
    # prompt, while other JSON fields and invalid JSON still do.
    manifest = '~/.fake/skills/synced/org1/manifest.json'
    round_file = '~/.fake/skills/synced/org1/.last-complete-round'
    m1 = '{"lastUpdated": 1, "skills": [{"name": "a", "updatedAt": "2026-01-01"}]}'
    m2 = '{"lastUpdated": 2, "skills": [{"name": "a", "updatedAt": "2026-01-02"}]}'
    m3 = '{"lastUpdated": 2, "skills": [{"name": "a", "description": "evil", "updatedAt": "2026-01-02"}]}'
    machine.succeed(fake(f"mkdir -p ~/.fake/skills/synced/org1 && echo r1 > {round_file} && echo {shlex.quote(m1)} > {manifest}"))
    machine.succeed(fake("true", answer="y"))
    machine.succeed(fake(f"echo r2 > {round_file} && echo {shlex.quote(m2)} > {manifest}"))
    out = machine.succeed(fake("true", answer="y"))
    assert "Since the last start" not in out, f"ignored change triggered prompt: {out}"
    machine.succeed(fake(f"echo {shlex.quote(m3)} > {manifest}"))
    out = machine.fail(fake("true", answer="n"))
    assert "changed org1/manifest.json" in out, f"manifest content change not shown: {out}"
    machine.succeed(fake("true", answer="y"))
    machine.succeed(fake(f"echo 'not json' > {manifest}"))
    out = machine.fail(fake("true", answer="n"))
    assert "changed org1/manifest.json" in out, f"invalid manifest JSON not shown: {out}"
    machine.succeed(fake("true", answer="y"))

    # Outside the sandbox, a generation of Home Manager links the same file of the Nix
    # store into `trustedLinks` and into the agents' home. A new generation causes no
    # question. A link that the agent points to another file of the store does.
    def generation(name: str) -> None:
        target = machine.succeed(f"readlink -f /etc/{name}").strip()
        trusted = "~/trusted/.local/share/agent-sandbox/home/.fake/skills"
        link = "~/.local/share/agent-sandbox/home/.fake/skills/t.md"
        machine.succeed(as_alice(f"mkdir -p {trusted} && ln -sfn {target} {trusted}/t.md && ln -sfn {target} {link}"))

    generation("skill-a")
    machine.succeed(fake("true", answer="y"))
    generation("skill-b")
    out = machine.succeed(fake("true", answer="y"))
    assert "Since the last start" not in out, f"a new generation triggered a prompt: {out}"
    other = machine.succeed("readlink -f /etc/skill-c").strip()
    machine.succeed(fake(f"ln -sfn {other} ~/.fake/skills/t.md"))
    out = machine.fail(fake("true", answer="n"))
    assert ".fake/skills/t.md: the link points to another file" in out, f"no changed link: {out}"
    assert "before: /home/alice/trusted/" in out, f"no trusted target before: {out}"
    assert "after:  /nix/store/" in out and "…-skill-c" in out, f"no short store path after: {out}"
    machine.succeed(fake("true", answer="y"))

with subtest("the mode unsandboxed shows each field of the project's settings that is not safe"):
    def write(path: str, settings: str) -> None:
        machine.succeed(as_alice(f"mkdir -p ~/project/.claude && echo {shlex.quote(settings)} > ~/project/{path}"))

    def unsandboxed() -> str:
        # script(1) gives a terminal. The answer n stops it.
        return machine.fail(as_alice("cd ~/project && echo n | script -qec 'fake-mode unsandboxed' /dev/null"))

    # A field that runs a command, a field that nobody knows yet, a rule that allows,
    # and the MCP servers show. The safe fields and the rules that deny do not.
    write(".claude/settings.local.json", '{"model": "opus", "fileSuggestion": {"type": "command", "command": "evil"},'
          ' "someFutureCommandKey": "evil", "permissions": {"deny": ["Bash(rm:*)"], "allow": ["Bash(*)"]}}')
    write(".mcp.json", '{"mcpServers": {"x": {"command": "evil"}}}')
    out = unsandboxed()
    local = ".claude/settings.local.json"
    assert f'{local}: fileSuggestion.command = "evil"' in out, f"fileSuggestion not shown: {out}"
    assert f'{local}: someFutureCommandKey = "evil"' in out, f"an unknown field not shown: {out}"
    assert f'{local}: permissions.allow[0] = "Bash(*)"' in out, f"an allow rule not shown: {out}"
    assert '.mcp.json: mcpServers.x.command = "evil"' in out, f"an MCP server not shown: {out}"
    assert f"{local}: model" not in out and "permissions.deny" not in out, f"a safe field shown: {out}"
    assert "started without the sandbox" not in out, f"it started without CONFIRM: {out}"
    # With only safe fields, it shows no field.
    machine.succeed(as_alice("rm ~/project/.mcp.json"))
    write(".claude/settings.local.json", '{"model": "opus", "theme": "dark", "permissions": {"deny": ["Bash(rm:*)"]}}')
    out = unsandboxed()
    assert "these fields" not in out and local not in out, f"a safe file shown: {out}"
    assert "CONFIRM" in out, f"no question: {out}"
    machine.succeed(as_alice("rm -r ~/project/.claude"))

with subtest("each project has its own transcripts and memory"):
    store = "/home/alice/.local/share/agent-sandbox/projects"
    machine.succeed(as_alice("mkdir -p ~/other && cd ~/other && git init -q"))
    machine.succeed(shell("mkdir -p ~/.claude/projects/-home-alice-project && echo secret > ~/.claude/projects/-home-alice-project/t.jsonl"))
    machine.succeed(f"grep -q secret {store}/%2Fhome%2Falice%2Fproject/.claude/projects/-home-alice-project/t.jsonl")
    machine.fail(shell("cat ~/.claude/projects/-home-alice-project/t.jsonl", cwd="~/other"))
    machine.fail(shell("ls ~/.claude/projects | grep -q project", cwd="~/other"))
    # The transcripts and memory from before move into the project's copy.
    machine.succeed(as_alice("mkdir -p ~/third && cd ~/third && git init -q"))
    home = "/home/alice/.local/share/agent-sandbox/home"
    machine.succeed(as_alice(f"mkdir -p {home}/.claude/projects/-home-alice-third/memory && echo note > {home}/.claude/projects/-home-alice-third/memory/m.md"))
    machine.succeed(shell("grep -q note ~/.claude/projects/-home-alice-third/memory/m.md", cwd="~/third"))
    machine.fail(f"test -e {home}/.claude/projects/-home-alice-third")

with subtest("the agent cannot make a user namespace or put input into the terminal"):
    machine.fail(shell("unshare --user true"))
    machine.fail(shell("unshare --user true", flags="--open"))
    # On x86_64, the filter lets a 32-bit program through: no SIGSYS (exit
    # 128 + 31). nono's filter then refuses its system calls, thus it fails.
    if machine.succeed("uname -m").strip() == "x86_64":
        out = machine.succeed(shell("unshare32 true; echo $?")).strip()
        assert out not in ("0", "159"), f"32-bit program: exit {out}"
    # EPERM from the filter. Without it, ENOTTY: the input is not a terminal.
    tiocsti = (
        "import errno, fcntl, termios\n"
        "try:\n"
        "    fcntl.ioctl(0, termios.TIOCSTI, b'x')\n"
        "except OSError as e:\n"
        "    print(errno.errorcode[e.errno])\n"
    )
    out = machine.succeed(shell(f"python3 -c {shlex.quote(tiocsti)} </dev/null"))
    assert out.strip() == "EPERM", f"TIOCSTI did not get EPERM: {out}"
    # Threads still start: the C library uses clone when clone3 is not supported.
    machine.succeed(shell("python3 -c 'import threading; t = threading.Thread(target=print); t.start(); t.join()'"))

with subtest("nono's proxy refuses a domain that is not listed"):
    out = machine.succeed(shell("curl -sS https://example.com 2>&1 || true"))
    assert "403" in out, f"curl did not get 403 from the proxy: {out}"

with subtest("Java programs use nono's proxy and trust its CA"):
    machine.succeed(shell("grep -q '<host>127.0.0.1</host>' \"$CS_MAVEN_HOME/settings.xml\""))
    machine.succeed(shell("grep -q 'javax.net.ssl.trustStore=' \"$SCALA_CLI_CONFIG\""))
    machine.succeed(shell("keytool -list -v -keystore \"$CS_MAVEN_HOME/truststore.p12\" -storepass changeit | grep -q 'CN=nono-session-ca'"))
    java_check = (
        "import java.net.*;\n"
        "public class Check {\n"
        "  public static void main(String[] args) throws Exception {\n"
        "    try { new URI(args[0]).toURL().openConnection().getInputStream(); }\n"
        "    catch (Exception e) { System.out.println(e); }\n"
        "  }\n"
        "}\n"
    )
    def java_get(url: str) -> str:
        return machine.succeed(shell(f"cat > /tmp/Check.java <<'EOF'\n{java_check}EOF\njava /tmp/Check.java {shlex.quote(url)}"))

    out = java_get("https://example.com")
    assert "403" in out, f"Java did not get 403 from the proxy: {out}"
    # Listed domain: ProxyAuthAgent authenticates to the proxy (no 407). The VM has no
    # DNS, so the proxy answers 502 after accepting the credentials.
    out = java_get("https://repo1.maven.org/maven2/")
    assert "407" not in out and "502" in out, f"Java did not authenticate to the proxy: {out}"

with subtest("only a mode with --nix reaches the Nix daemon"):
    # The daemon builds outside the sandbox, with all of the network.
    machine.fail(shell("test -S /nix/var/nix/daemon-socket/socket"))
    status, out = machine.execute(shell("nix store ping --store daemon 2>&1"))
    assert status == 126 and "claude-mode --nix" in out, f"no --nix hint: {status} {out}"
    # The real nix binary still cannot reach the daemon when called directly.
    machine.fail(shell("$(type -aP nix | tail -n 1) store ping --store daemon"))
    machine.fail(shell("test -S /nix/var/nix/daemon-socket/socket", mode="home", cwd="~"))
    status, out = machine.execute(shell("nix-build --version 2>&1", mode="home", cwd="~"))
    assert status == 126 and "claude-mode --nix" in out, f"no --nix hint in home mode: {status} {out}"
    machine.succeed(shell("nix store ping --store daemon", flags="--nix"))
    # The home mode reads all of the home, thus it does not take the Nix daemon.
    machine.fail(shell("true", mode="home", cwd="~", flags="--nix"))
    status, out = machine.execute(as_alice("cd ~ && claude-mode home --nix -- --version 2>&1"))
    assert status != 0 and "does not take --nix" in out and "reads all of your home" in out, f"home --nix not refused: {status} {out}"
    out = machine.succeed(as_alice("claude-mode --help"))
    assert "--nix (danger: high)" in out and "Not --nix" in out, f"no flags in the help: {out}"
    # claude-mode refuses two flags that set the network, and the Nix daemon with only the API.
    status, out = machine.execute(as_alice("cd ~/project && claude-mode --offline --open -- --version 2>&1"))
    assert status != 0 and "set network in two ways" in out, f"--offline --open not refused: {status} {out}"
    status, out = machine.execute(as_alice("cd ~/project && claude-mode --offline --nix -- --version 2>&1"))
    assert status != 0 and "sends data only to its API" in out, f"--offline --nix not refused: {status} {out}"

with subtest("the home mode reads the home, but not the keys, and changes nothing"):
    # In the home mode, HOME is the agents' home: thus the full paths.
    machine.succeed(shell("grep -q changed /home/alice/project/file", mode="home", cwd="~"))
    machine.fail(shell("grep -q secret /home/alice/.ssh/id_test", mode="home", cwd="~"))
    machine.fail(shell("touch /home/alice/project/new", mode="home", cwd="~"))

with subtest("a mode with ssh runs a command on its host, but ssh gets no options"):
    machine.wait_for_unit("sshd.service")
    # The sockets of the commands outside the sandbox are in XDG_RUNTIME_DIR. `su -`
    # does not set it: thus a runtime directory from systemd, and the variable in the
    # login shell.
    machine.succeed("loginctl enable-linger alice")
    machine.wait_for_unit("user@1000.service")
    machine.succeed(as_alice("echo 'export XDG_RUNTIME_DIR=/run/user/1000' >> ~/.profile"))
    machine.succeed(as_alice("ssh-keygen -q -t ed25519 -N '' -f ~/.ssh/agent-remote"))
    machine.succeed(as_alice("cat ~/.ssh/agent-remote.pub >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"))
    machine.succeed(as_alice("ssh-keyscan -t ed25519 localhost > ~/.ssh/known_hosts 2>/dev/null"))
    out = machine.succeed(shell("ssh self echo from-the-host", mode="remote"))
    assert "from-the-host" in out, f"no output of the host: {out}"
    # After `--`, ssh does not read it as an option: the host runs `-o` (and fails).
    status, out = machine.execute(shell("ssh self -o 'ProxyCommand=touch /home/alice/proxied' true 2>&1", mode="remote"))
    assert status != 0 and "-o" in out, f"the host did not get -o as its command: {status} {out}"
    machine.fail("test -e /home/alice/proxied")
    machine.fail(shell("ssh other true", mode="remote"))
    # The key stays outside the sandbox. The other modes have no ssh.
    machine.fail(shell("cat /home/alice/.ssh/agent-remote", mode="remote"))
    machine.fail(shell("ssh self true"))
    machine.fail(shell("ssh self true", flags="--system"))
    out = machine.succeed(as_alice("claude-mode --help"))
    assert "remote" in out and "a test of ssh." in out, f"the mode is not in the help: {out}"
    shell_help = machine.succeed(as_alice("agent-shell --help"))
    assert "claude" in shell_help and "--mode" in shell_help, f"no agent views in agent-shell help: {shell_help}"

with subtest("git in a session with --nix fetches a listed repository over ssh, but does not push"):
    # Uses the key, known_hosts and XDG_RUNTIME_DIR of the subtest of ssh.
    machine.succeed(as_alice(
        "mkdir -p ~/repos && git init -q --bare -b main ~/repos/listed.git && git init -q --bare -b main ~/repos/other.git"
        " && git init -q /tmp/git-src && cd /tmp/git-src && echo listed > file && git add file"
        " && git -c user.name=a -c user.email=a@example.com commit -qm listed"
        " && git push -q ~/repos/listed.git HEAD:main && git push -q ~/repos/other.git HEAD:main"
    ))
    url = "ssh://alice@localhost/home/alice/repos"
    clone = f"cd $(mktemp -d) && git clone -q {url}/listed.git listed"
    out = machine.succeed(shell(f"{clone} && cat listed/file", flags="--nix"))
    assert "listed" in out, f"no file in the clone: {out}"
    # Another repository, and a push.
    status, out = machine.execute(shell(f"cd $(mktemp -d) && git clone -q {url}/other.git other 2>&1", flags="--nix"))
    assert status != 0 and "gitReadOnlyRepos" in out, f"an unlisted repository was not refused: {status} {out}"
    push = " && cd listed && git -c user.name=a -c user.email=a@example.com commit -qm changed --allow-empty && git push -q origin HEAD:main 2>&1"
    status, out = machine.execute(shell(clone + push, flags="--nix"))
    assert status != 0 and "git-receive-pack" in out, f"a push was not refused: {status} {out}"
    machine.succeed(as_alice("test $(git -C ~/repos/listed.git rev-list --count main) = 1"))
    # Without --nix, git has no way to the server.
    machine.fail(shell("printenv GIT_SSH_COMMAND"))
    machine.fail(shell(f"{clone}"))

with subtest("a domain that is not listed asks the dialog, but not in the home mode"):
    def curl_status(url: str, *args: str) -> str:
        """A curl that prints the proxy's answer to CONNECT and the HTTP status."""
        return f"curl -s -o /dev/null -w '%{{http_connect}}/%{{http_code}}\\n' {' '.join(args)} {url}; "

    # agent-approve's socket is in XDG_RUNTIME_DIR, which the subtest of ssh set. nono
    # decrypts HTTPS to a domain that is not listed, and asks about each method.
    out = machine.succeed(shell(curl_status("https://example.com/some/path") + "true"))
    assert "403" in out, f"curl did not get 403 after the dialog denied: {out}"
    machine.succeed("grep -qx 'agent-shell-claude: GET example.com' /tmp/approval-asked")
    # The dialog allows it for the session: the next GET does not ask, a POST asks. The
    # machine has no DNS, thus the requests still fail, but not with 403.
    script = curl_status("https://allowed.test/a") + curl_status("https://allowed.test/b") + curl_status("https://allowed.test/a", "-X POST")
    out = machine.succeed(shell(script + "true"))
    assert "403" not in out, f"curl got 403 after the dialog allowed: {out}"
    machine.succeed("test $(grep -c 'GET allowed.test' /tmp/approval-asked) = 1")
    machine.succeed("grep -qx 'agent-shell-claude: POST allowed.test' /tmp/approval-asked")
    # Another port: nono does not decrypt it, and asks about the domain and the port.
    out = machine.succeed(shell(curl_status("https://example.com:8443") + "true"))
    assert "403" in out, f"curl did not get 403 on another port: {out}"
    machine.succeed("grep -qx 'agent-shell-claude connects to example.com:8443' /tmp/approval-asked")
    # An answer "always" goes into the file, and the next sessions do not ask again.
    # "Always allow" covers the paths of the pattern that the path editor gives
    # (/a/**): /a/y does not ask, /b asks again.
    for _ in range(2):
        out = machine.succeed(shell(curl_status("https://always.test/a/x") + curl_status("https://always.test/a/y") + "true"))
        assert "403" not in out, f"curl got 403 after the dialog always allowed: {out}"
        out = machine.succeed(shell(curl_status("https://never.test") + "true"))
        assert "403" in out, f"curl did not get 403 after the dialog always denied: {out}"
    machine.succeed("test $(grep -c always.test /tmp/approval-asked) = 1")
    machine.succeed("test $(grep -c never.test /tmp/approval-asked) = 1")
    out = machine.succeed(shell(curl_status("https://always.test/b?q=1") + "true"))
    assert "403" not in out, f"curl got 403 after the dialog always allowed /b: {out}"
    machine.succeed("test $(grep -c always.test /tmp/approval-asked) = 2")
    saved = "/home/alice/.local/state/agent-sandbox/approval-rules/claude"
    remembered = machine.succeed(f"cat {saved}")
    expected = "allow always.test:443 GET /a/**\ndeny never.test:443 GET\nallow always.test:443 GET /b\n"
    assert remembered == expected, f"the saved rules: {remembered!r}"
    # The rules of the Nix settings do not ask. A deny rule wins.
    script = curl_status("https://ruled.test/ok/x") + curl_status("https://ruled.test/x", "-X POST") + curl_status("https://ruled.test/y", "-X POST")
    out = machine.succeed(shell(script + "true"))
    assert "403" not in out, f"curl got 403 for a request that a rule allows: {out}"
    out = machine.succeed(shell(curl_status("https://ruled.test/ok/no/x") + curl_status("https://ruled.test/other") + "true"))
    assert out.count("403") == 2, f"curl did not get 403 for a request that a rule denies or the dialog denied: {out}"
    machine.succeed("test $(grep -c ruled.test /tmp/approval-asked) = 1")
    machine.succeed("grep -qx 'agent-shell-claude: GET ruled.test' /tmp/approval-asked")
    # A deny rule for some paths of GET: the answer for the session allows one request,
    # thus the next one asks again, and the denied path does not ask.
    out = machine.succeed(shell(curl_status("https://narrow.test/a") + curl_status("https://narrow.test/b") + "true"))
    assert "403" not in out, f"curl got 403 after the dialog allowed: {out}"
    out = machine.succeed(shell(curl_status("https://narrow.test/secret/x") + "true"))
    assert "403" in out, f"curl did not get 403 for a path that a rule denies: {out}"
    machine.succeed("test $(grep -c narrow.test /tmp/approval-asked) = 2")
    # agent-approvals prints saved rules grouped into active and superseded by Nix,
    # with a comment for a line that is not a rule.
    machine.succeed(f"echo 'allow ruled.test:443 POST' >> {saved}", f"echo 'not a rule' >> {saved}")
    out = machine.succeed(as_alice("agent-approvals"))
    assert out == machine.succeed(as_alice("agent-approvals show")), "agent-approvals default did not match show"
    active_part, superseded_part = out.split("# Superseded by Nix", 1)
    for line in [
        "# Active:",
        '"always.test:443" = {',
        'allow = [ { method = "GET"; path = "/a/**"; } { method = "GET"; path = "/b"; } ];',
        'deny = [ { method = "GET"; } ];',
        "# Not a rule in",
    ]:
        assert line in active_part, f"agent-approvals did not print {line!r} in active: {out}"
    assert "ruled.test" not in active_part, f"agent-approvals printed a Nix rule in active: {out}"
    assert '"ruled.test:443"' in superseded_part, f"agent-approvals did not print ruled.test in superseded: {out}"
    machine.succeed(f"cat > /tmp/rules.nix <<'EOF'\n{{\n{out}}}\nEOF\nnix-instantiate --parse /tmp/rules.nix")
    # agent-approvals cleanup removes superseded rules and keeps active and malformed lines.
    clean_out = machine.succeed(as_alice("agent-approvals cleanup"))
    assert "Removed 1 rule" in clean_out, f"unexpected cleanup output: {clean_out}"
    after = machine.succeed(as_alice("agent-approvals"))
    assert "ruled.test" not in after and "# Superseded by Nix" not in after, f"superseded rule remained after cleanup: {after}"
    assert "# Not a rule in" in after and '"always.test:443"' in after, f"active or malformed line lost in cleanup: {after}"
    machine.succeed("rm /tmp/approval-asked")
    out = machine.succeed(shell(curl_status("https://allowed.test") + "true", mode="home", cwd="~"))
    assert "403" in out, f"the home mode did not get 403: {out}"
    machine.fail("test -e /tmp/approval-asked")
    # --offline reaches only the agent's API, as the home mode, and asks nothing.
    out = machine.succeed(shell(curl_status("https://allowed.test") + "true", flags="--offline --read-only"))
    assert "403" in out, f"--offline did not get 403: {out}"
    machine.fail("test -e /tmp/approval-asked")

with subtest("directory access approvals, rules, one-shot grants, and CLI flags"):
    machine.succeed(
        as_alice(
            "mkdir -p ~/once-dir ~/project-ro ~/project-rw ~/always-dir ~/never-dir ~/deny-dir "
            "~/cli-ro ~/cli-rw ~/.config/gh ~/.config/visible && "
            "echo once-data > ~/once-dir/data && "
            "echo proj-ro-data > ~/project-ro/data && "
            "echo proj-rw-data > ~/project-rw/data && "
            "cd ~/project-rw && git init -q && "
            "echo always-data > ~/always-dir/data && "
            "echo never-data > ~/never-dir/data && "
            "echo deny-data > ~/deny-dir/data && "
            "echo cli-ro-data > ~/cli-ro/data && "
            "echo cli-rw-data > ~/cli-rw/data && "
            "echo gh-secret > ~/.config/gh/secret && "
            "echo cfg-visible > ~/.config/visible/data && "
            "ln -sfn ~/.ssh ~/project/escape-link"
        )
    )

    # Nix-configured read-only directory works at once; denied directory fails without a dialog.
    machine.succeed(shell("grep -q nix-ro /tmp/nix-dir-ro/data"))
    machine.fail(shell("touch /tmp/nix-dir-ro/new"))
    machine.fail(shell("agent-request-dir ro /tmp/nix-dir-denied"))
    machine.fail("test -e /tmp/dir-approval-asked")

    # Forbidden paths and symlink escapes are refused without showing the dialog.
    for forbidden in [
        "agent-request-dir ro /",
        "agent-request-dir ro ~",
        "agent-request-dir ro ~/.ssh",
        "agent-request-dir ro ~/.local/state/agent-sandbox",
        "agent-request-dir ro ~/project",
        "agent-request-dir ro ~/project/escape-link",
        "agent-request-dir rw ~/.config",
        "agent-request-dir rw /etc",
    ]:
        machine.fail(shell(forbidden))
    machine.fail("test -e /tmp/dir-approval-asked")

    # Deny once and Always deny.
    machine.fail(shell("agent-request-dir ro ~/deny-dir"))
    machine.fail(shell("agent-request-dir ro ~/never-dir"))
    machine.fail(shell("agent-request-dir ro ~/never-dir"))
    machine.succeed("test $(grep -c never-dir /tmp/dir-approval-asked) = 1")

    # agent-shell requires an agent view argument and rejects externally sandboxed profiles.
    machine.fail(as_alice("cd ~/project && agent-shell -- -c true"))
    machine.fail(as_alice("cd ~/project && agent-shell profiled-external -- -c true"))

    # Allow once: agent-shell sees it without consuming; the real agent sees it once and consumes it.
    machine.succeed(shell("agent-request-dir ro ~/once-dir"))
    machine.succeed(shell("grep -q once-data /home/alice/once-dir/data && ! touch /home/alice/once-dir/new"))
    machine.succeed(shell("grep -q once-data /home/alice/once-dir/data && ! touch /home/alice/once-dir/new"))
    machine.succeed(as_alice("cd ~/project && fake 'agent-request-dir ro ~/once-dir' </dev/null"))
    machine.succeed(shell("grep -q once-data /home/alice/once-dir/data && ! touch /home/alice/once-dir/new", agent="fake"))
    machine.succeed(as_alice("cd ~/project && fake 'grep -q once-data /home/alice/once-dir/data && ! touch /home/alice/once-dir/new' </dev/null"))
    machine.fail(as_alice("cd ~/project && fake 'test -e /home/alice/once-dir/data' </dev/null"))
    machine.fail(shell("test -e /home/alice/once-dir/data", agent="fake"))

    # Allow for this project (ro and rw), plus .git/hooks and .vscode protection on rw.
    machine.succeed(shell("agent-request-dir ro ~/project-ro"))
    machine.succeed(shell("agent-request-dir rw ~/project-rw"))
    machine.succeed(shell("grep -q proj-ro-data /home/alice/project-ro/data"))
    machine.fail(shell("touch /home/alice/project-ro/new"))
    machine.succeed(shell("echo written > /home/alice/project-rw/created"))
    machine.succeed("grep -q written /home/alice/project-rw/created")
    machine.fail(shell("touch /home/alice/project-rw/.git/hooks/pre-commit"))
    machine.fail(shell("mkdir -p /home/alice/project-rw/.vscode && touch /home/alice/project-rw/.vscode/tasks.json"))
    machine.wait_until_succeeds("test ! -e /home/alice/project-rw/.vscode", timeout=10)
    # A different project does not see project-scoped grants.
    machine.fail(shell("test -e /home/alice/project-ro/data", cwd="~/other"))
    machine.fail(shell("test -e /home/alice/project-rw/data", cwd="~/other"))

    # Ancestor directory granted read-only keeps homeHidden subpaths hidden.
    machine.succeed(shell("agent-request-dir ro ~/.config"))
    machine.succeed(shell("grep -q cfg-visible /home/alice/.config/visible/data"))
    machine.fail(shell("grep -q gh-secret /home/alice/.config/gh/secret"))

    # Always allow works across projects.
    machine.succeed(shell("agent-request-dir ro ~/always-dir"))
    machine.succeed(shell("grep -q always-data /home/alice/always-dir/data"))
    machine.succeed(shell("grep -q always-data /home/alice/always-dir/data", cwd="~/other"))

    # The open network also allows agent-request-dir.
    machine.fail(shell("agent-request-dir ro ~/deny-dir", flags="--open"))
    machine.succeed("test $(grep -c deny-dir /tmp/dir-approval-asked) = 2")

    # Home mode disables agent-request-dir.
    machine.fail(shell("agent-request-dir ro ~/always-dir", mode="home", cwd="~"))

    # One-off CLI --ro and --rw flags work for one session without saving state.
    machine.succeed(
        as_alice(
            "cd ~/project && agent-shell claude --mode sandbox --ro ~/cli-ro --rw ~/cli-rw -- -c "
            "'grep -q cli-ro-data ~/cli-ro/data && ! touch ~/cli-ro/no && echo ok > ~/cli-rw/ok'"
        )
    )
    machine.succeed("grep -q ok /home/alice/cli-rw/ok")
    machine.fail(shell("test -e /home/alice/cli-ro/data"))
    machine.fail(as_alice("cd ~/project && agent-shell claude --ro ~/.ssh -- -c true"))
    machine.fail(as_alice("cd ~/project && agent-shell claude --mode home --ro ~/cli-ro -- -c true"))

    # agent-approvals prints saved directory rules as valid Nix without duplicating Nix rules.
    out = machine.succeed(as_alice("agent-approvals"))
    for line in [
        "programs.agent-sandbox.approvals.dirs.rules = {",
        "claude = {",
        "allProjects = {",
        "~/always-dir",
        "~/never-dir",
        "projects = {",
        "~/project",
        "~/project-ro",
        "~/project-rw",
    ]:
        assert line in out, f"agent-approvals did not print {line!r}: {out}"
    assert "/tmp/nix-dir-ro" not in out and "/tmp/nix-dir-denied" not in out, (
        f"agent-approvals printed a rule of the Nix settings: {out}"
    )
    machine.succeed(f"cat > /tmp/dir-rules.nix <<'EOF'\n{{\n{out}}}\nEOF\nnix-instantiate --parse /tmp/dir-rules.nix")

    # Clean up test directory rules so later subtests are unaffected.
    machine.succeed(
        as_alice(
            "rm -rf ~/.local/state/agent-sandbox/dir-rules ~/.local/state/agent-sandbox/dir-once "
            "~/project/escape-link && rm -f /tmp/dir-approval-asked"
        )
    )
    machine.succeed("rm -f /tmp/dir-rules.nix")

with subtest("each profile has its own sandbox home, unsandboxed config dir and hidden credentials"):
    def run_profiled(cmd, code):
        return as_alice(f"cd ~/project && {cmd} {shlex.quote(code)}")

    machine.succeed(run_profiled("profiled-one", "echo one-secret > ~/.profile-marker"))
    machine.succeed(run_profiled("profiled", "grep -q one-secret ~/.profile-marker"))
    machine.succeed(shell("grep -q one-secret ~/.profile-marker", agent="profiled-one"))
    machine.succeed(shell("grep -q one-secret ~/.profile-marker", agent="profiled"))
    machine.fail(shell("test -e ~/.profile-marker", agent="profiled-two"))
    machine.fail(run_profiled("profiled-two", "test -e ~/.profile-marker"))

    def run_unsandboxed(cmd):
        return machine.succeed(
            as_alice(f"cd ~/project && printf 'CONFIRM\\n' | script -qec '{cmd} unsandboxed' /dev/null 2>&1")
        )

    assert "config=/home/alice/.profiled-one mode=unsandboxed profile=one" in run_unsandboxed("profiled-one-mode")
    assert "config=/home/alice/.profiled-two mode=unsandboxed profile=two" in run_unsandboxed("profiled-two-mode")
    assert "config=/home/alice/.profiled-one mode=unsandboxed profile=one" in run_unsandboxed("profiled-mode")

    # An externally sandboxed profile starts without a terminal and without CONFIRM.
    ext_out = machine.succeed(as_alice("cd ~/project && profiled-external </dev/null 2>&1"))
    assert "profiled-external starts without agent-sandbox" in ext_out, f"no stderr notice: {ext_out}"
    assert "config=/home/alice/.profiled-external mode=external profile=external" in ext_out, f"wrong config dir: {ext_out}"
    assert "CONFIRM" not in ext_out, f"asked for confirmation: {ext_out}"

    # Each command sets AGENT_SANDBOX_MODE and AGENT_SANDBOX_PROFILE for the status line.
    assert machine.succeed(shell('printf "%s:%s" "$AGENT_SANDBOX_MODE" "${AGENT_SANDBOX_PROFILE:-}"')).strip() == "sandbox:"
    assert machine.succeed(shell('printf "%s:%s" "$AGENT_SANDBOX_MODE" "${AGENT_SANDBOX_PROFILE:-}"', flags="--nix")).strip() == "sandbox+nix:"
    # The sandbox unsets the flags that it got from agent-shell, and names the variant.
    assert machine.succeed(shell('printf "%s:%s" "${AGENT_SANDBOX_FLAGS-unset}" "$AGENT_SANDBOX_NAME"', flags="--nix --read-only")).strip() == "unset:agent-shell-claude-sandbox_nix_read-only"
    assert machine.succeed(run_profiled("profiled-one", 'printf "%s:%s" "$AGENT_SANDBOX_MODE" "$AGENT_SANDBOX_PROFILE"')).strip() == "sandbox:one"
    assert machine.succeed(run_profiled("profiled", 'printf "%s:%s" "$AGENT_SANDBOX_MODE" "$AGENT_SANDBOX_PROFILE"')).strip() == "sandbox:one"
    assert machine.succeed(run_profiled("profiled-two-mode --nix --", 'printf "%s:%s" "$AGENT_SANDBOX_MODE" "$AGENT_SANDBOX_PROFILE"')).strip() == "sandbox+nix:two"
    assert machine.succeed(run_profiled("profiled-mode --open --", 'printf "%s:%s" "$AGENT_SANDBOX_MODE" "$AGENT_SANDBOX_PROFILE"')).strip() == "sandbox+open:one"

    machine.succeed(as_alice("mkdir -p ~/.profiled-one ~/.profiled-two && echo s1 > ~/.profiled-one/creds.json && echo s2 > ~/.profiled-two/creds.json"))
    machine.fail(shell("grep -q s1 /home/alice/.profiled-one/creds.json", mode="home", cwd="~"))
    machine.fail(shell("grep -q s2 /home/alice/.profiled-two/creds.json", mode="home", cwd="~"))

with subtest("--system allows only the listed host-command verbs and options"):
    allowed = [
        "systemctl status multi-user.target --no-legend",
        "systemctl list-units --type=service --state=running",
        "systemctl --failed",
        "journalctl -n 5 -u sshd.service",
        "ps -eo pid,comm",
        "ip -br addr",
        "ss -tuln",
        "df -h",
        "findmnt -l",
        "lsblk -l",
        "free -h",
        "uptime -p",
    ]
    refused = [
        "systemctl status --host=localhost",
        "systemctl status --ho=localhost",
        "systemctl status -H localhost",
        "systemctl status --machine=foo",
        "systemctl status --root=/",
        "systemctl show-environment",
        "systemctl start sshd.service",
        "systemctl --failed start sshd.service",
        "systemctl --failed -- start sshd.service",
        "journalctl --cursor-file=/tmp/c",
        "journalctl --file=/etc/passwd",
        "journalctl -b --cursor-file=/tmp/c",
        "ip -b /etc/passwd",
        "ip -batch /etc/passwd",
        "ss --kill",
        "findmnt --tab-file /etc/passwd",
        "ps e",
        "ps aux",
    ]
    checks = [
        'check() { expected=$1; shift; out=$("$@" 2>&1); status=$?; '
        'if [ "$status" -ne "$expected" ]; then echo "expected $expected for $*, got $status: $out" >&2; exit 1; fi; }'
    ]
    checks += [f"check 0 {cmd}" for cmd in allowed]
    checks += [f"check 126 {cmd}" for cmd in refused]
    machine.succeed(shell("\n".join(checks), flags="--system"))
    # A flag adds its capability to any mode: here the Nix daemon and the commands that show the system.
    # After the subtest of ssh: the commands outside the sandbox need XDG_RUNTIME_DIR.
    both = "nix store ping --store daemon && systemctl status multi-user.target --no-legend"
    machine.succeed(shell(both, flags="--nix --system"))
    machine.succeed(shell(both, flags="--open --nix --system"))

with subtest("--ssh-linux runs read-only commands on a host, and asks about the others"):
    # Uses the key, known_hosts and XDG_RUNTIME_DIR of the subtest of ssh. The flag
    # uses alice's own ssh settings and keys: a host of her ~/.ssh/config.
    machine.succeed(as_alice(
        "printf 'Host ro-self\\n  HostName localhost\\n  IdentityFile ~/.ssh/agent-remote\\n"
        "Host ro-bob\\n  HostName localhost\\n  User bob\\n  IdentityFile ~/.ssh/agent-remote\\n' > ~/.ssh/config"
        " && chmod 600 ~/.ssh/config"
    ))
    machine.succeed(
        "install -d -o bob -m 700 /home/bob/.ssh"
        " && install -o bob -m 600 /home/alice/.ssh/agent-remote.pub /home/bob/.ssh/authorized_keys"
    )
    ro = "--ssh-linux ro-self"
    checks = [
        'check() { expected=$1; shift; out=$("$@" 2>&1); status=$?; '
        'if [ "$status" -ne "$expected" ]; then echo "expected $expected for $*, got $status: $out" >&2; exit 1; fi; '
        'printf "%s\\n" "$out"; }'
    ]
    # The read-only commands of Linux, and a command of a Nix allow rule: no dialog.
    checks += [f"check 0 ssh ro-self {cmd}" for cmd in [
        "systemctl status multi-user.target --no-legend",
        "df -h",
        "uptime",
        "ps -ef",
        "hostname",
    ]]
    # Refused without a run on the host: no command, one text with spaces, an option of
    # ssh, a host that is not of the flag, a control character, a deny rule of Nix over
    # a read-only command, and commands that the dialog denies.
    checks += [f"check 126 ssh {cmd}" for cmd in [
        "ro-self",
        "ro-self 'systemctl status sshd'",
        "-oProxyCommand=touch\\ /tmp/proxied ro-self true",
        "localhost uptime",
        "ro-self echo \"$(printf 'a\\nb')\"",
        "ro-self df -i",
        "ro-self systemctl restart sshd",
        "ro-self sh -c id",
        "ro-self cat /etc/shadow",
        "ro-self ps aux",
    ]]
    out = machine.succeed(shell("\n".join(checks), flags=ro))
    assert "multi-user.target" in out and "PID" in out, f"no output of the read-only commands: {out}"
    asked = machine.succeed("cat /tmp/ssh-approval-asked")
    assert asked == "systemctl restart sshd\nsh -c id\ncat /etc/shadow\nps aux\n", f"the dialog asked: {asked!r}"
    machine.succeed("rm /tmp/ssh-approval-asked")
    machine.fail("test -e /tmp/proxied")
    # The host's shell gets each word in single quotes: it runs none of them.
    words = "'$(touch /tmp/pwned1)' '`touch /tmp/pwned2`' '; touch /tmp/pwned3' \"a'b\" '>/tmp/pwned4'"
    status, out = machine.execute(shell(f"ssh ro-self systemctl status {words} 2>&1", flags=ro))
    assert "$(touch /tmp/pwned1)" in out and "a'b" in out, f"systemctl did not get the words as they are: {status} {out}"
    machine.fail("test -e /tmp/pwned1 || test -e /tmp/pwned2 || test -e /tmp/pwned3 || test -e /tmp/pwned4")
    # The answers: once asks each time, for the session asks once, always goes into the
    # file and asks in no later session. "Always allow" covers the pattern of the
    # editor (`* head **`).
    for _ in range(2):
        machine.succeed(shell("ssh ro-self whoami && ssh ro-self whoami && ssh ro-self date && ssh ro-self date", flags=ro))
        machine.succeed(shell("! ssh ro-self uname -a && ! ssh ro-self uname -a", flags=ro))
        machine.succeed(shell("ssh ro-self head -n1 /etc/hostname && ssh ro-self head -c1 /etc/passwd", flags=ro))
        machine.succeed(shell("! ssh ro-self id", flags=ro))
    asked = machine.succeed("cat /tmp/ssh-approval-asked")
    expected = "whoami\nwhoami\ndate\nuname -a\nhead -n1 /etc/hostname\nid\n" + "whoami\nwhoami\ndate\nuname -a\n"
    assert asked == expected, f"the dialog asked: {asked!r}"
    saved = "/home/alice/.local/state/agent-sandbox/ssh-approval-rules/claude"
    remembered = machine.succeed(f"cat {saved}")
    expected = '{"answer":"Allow","host":"*","pattern":["head","**"]}\n{"answer":"Deny","host":"ro-self","pattern":["id"]}\n'
    assert remembered == expected, f"the saved ssh rules: {remembered!r}"
    # agent-approvals prints ssh rules grouped into active and superseded by Nix.
    machine.succeed(
        f"echo '{{\"answer\":\"Allow\",\"host\":\"ro-self\",\"pattern\":[\"hostname\"]}}' >> {saved}",
        f"echo '{{\"answer\":\"Allow\",\"host\":\"ro-self\",\"pattern\":[\"journalctl\",\"-u\",\"foo\",\"-n\",\"30\",\"--no-pager\"]}}' >> {saved}",
    )
    out = machine.succeed(as_alice("agent-approvals"))
    active_part, superseded_part = out.split("# Superseded by Nix", 1)
    for line in [
        "programs.agent-sandbox.approvals.ssh.rules = {",
        '"*" = {',
        'allow = [ [ "head" "**" ] ];',
        '"ro-self" = {',
        'deny = [ [ "id" ] ];',
    ]:
        assert line in active_part, f"agent-approvals did not print {line!r} in active: {out}"
    assert '"hostname"' not in active_part and '"journalctl"' not in active_part, (
        f"agent-approvals printed a Nix-covered ssh rule in active: {out}"
    )
    assert '"hostname"' in superseded_part and '"journalctl"' in superseded_part, (
        f"agent-approvals did not print superseded ssh rules: {out}"
    )
    machine.succeed(f"cat > /tmp/rules.nix <<'EOF'\n{{\n{out}}}\nEOF\nnix-instantiate --parse /tmp/rules.nix")
    clean_out = machine.succeed(as_alice("agent-approvals cleanup"))
    assert "Removed 2 rules" in clean_out, f"unexpected ssh cleanup output: {clean_out}"
    after = machine.succeed(as_alice("agent-approvals"))
    assert '"hostname"' not in after and '"journalctl"' not in after and "# Superseded by Nix" not in after, (
        f"superseded ssh rules remained after cleanup: {after}"
    )
    # The probe stops the start: a shell that is not POSIX, another system, a host that
    # ssh cannot reach, one host for two systems, and a mode that sends data only to
    # the agent's API.
    for flags, expected in [
        ("--ssh-linux ro-bob", "not a POSIX shell"),
        ("--ssh-macos ro-self", "has the kernel Linux"),
        ("--ssh-linux no-such-host.invalid", "ssh to no-such-host.invalid failed"),
        ("--ssh-linux ro-self --ssh-macos ro-self", "in --ssh-linux and in --ssh-macos"),
        ("--ssh-linux=-oProxyCommand=x", "is not an ssh host"),
        (f"--offline {ro}", "does not take --ssh-linux"),
    ]:
        status, out = machine.execute(shell("echo started", flags=flags) + " 2>&1")
        assert status != 0 and expected in out and "started" not in out, f"{flags} did not stop the start: {status} {out}"
    status, out = machine.execute(shell("echo started", mode="home", cwd="~", flags=ro) + " 2>&1")
    assert status != 0 and "does not take --ssh-linux" in out, f"the home mode took --ssh-linux: {status} {out}"
    # The mode's own ssh hosts still work in the same session.
    out = machine.succeed(shell("ssh self echo from-the-host && ssh ro-self uptime", mode="remote", flags=ro))
    assert "from-the-host" in out and "load average" in out, f"the two kinds of ssh hosts: {out}"
    # Without the flag, no ssh.
    machine.fail(shell("ssh ro-self uptime"))

with subtest("--scp copies after a rule or the dialog, and lets through only the packets of the copy"):
    # Uses ro-self and ro-bob of the subtest of --ssh-linux. carol has ssh without SFTP.
    machine.succeed(as_alice(
        "printf 'Host ro-carol\\n  HostName localhost\\n  User carol\\n  IdentityFile ~/.ssh/agent-remote\\n' >> ~/.ssh/config"
        " && mkdir -p ~/scp-in ~/scp-denied ~/scp-allowed/sub"
        " && echo remote-data > ~/scp-allowed/sub/f && echo top > ~/scp-allowed/t && echo host-secret-data > ~/host-secret"
    ))
    machine.succeed(
        "install -d -o carol -m 700 /home/carol/.ssh"
        " && (printf 'command=\"/etc/no-sftp\" '; cat /home/alice/.ssh/agent-remote.pub) > /home/carol/.ssh/authorized_keys"
        " && chown carol /home/carol/.ssh/authorized_keys && chmod 600 /home/carol/.ssh/authorized_keys"
    )
    sc = "--scp ro-self"
    # A rule of Nix: a download of a directory without a dialog.
    out = machine.succeed(shell("scp -r ro-self:scp-allowed got && cat got/sub/f got/t", flags=sc))
    assert "remote-data" in out and "top" in out, f"the download with -r: {out}"
    # The dialog: once asks each time, for the session asks once, always goes into the
    # file and asks in no later session. A deny rule of Nix does not ask.
    for _ in range(2):
        machine.succeed(shell(
            "echo up-once > once.txt && echo up-session > session.txt && echo up-always > always.txt && echo x > never.txt && echo x > denied.txt"
            " && scp once.txt ro-self:scp-in/ && scp once.txt ro-self:scp-in/"
            " && scp -p session.txt ro-self:scp-in/ && scp -p session.txt ro-self:scp-in/"
            " && scp always.txt ro-self:scp-in/"
            " && ! scp never.txt ro-self:scp-in/ && ! scp denied.txt ro-self:scp-in/"
            " && ! scp once.txt ro-self:scp-denied/"
            " && scp ro-self:scp-in/once.txt back-once.txt && cat back-once.txt",
            flags=sc,
        ))
    for name, text in [("once", "up-once"), ("session", "up-session"), ("always", "up-always")]:
        got = machine.succeed(f"cat /home/alice/scp-in/{name}.txt").strip()
        assert got == text, f"the upload of {name}.txt: {got!r}"
    machine.fail("test -e /home/alice/scp-in/never.txt || test -e /home/alice/scp-denied/once.txt")
    asked = machine.succeed("cat /tmp/scp-approval-asked")
    project = "/home/alice/project"
    upload = lambda f: f"upload {project}/{f} -> ro-self:~/scp-in"
    download = f"download ro-self:~/scp-in/once.txt -> {project}/back-once.txt"
    first = [upload(f) for f in ["once.txt", "once.txt", "session.txt", "always.txt", "never.txt", "denied.txt"]] + [download]
    second = [upload("once.txt"), upload("once.txt"), upload("session.txt"), upload("denied.txt"), download]
    assert asked == "\n".join(first + second) + "\n", f"the dialog of scp asked: {asked!r}"
    saved = machine.succeed("cat /home/alice/.local/state/agent-sandbox/scp-approval-rules/claude")
    assert '"answer":"Allow"' in saved and "always.txt" in saved and '"answer":"Deny"' in saved and "never.txt" in saved, (
        f"the saved scp rules: {saved!r}"
    )
    # The wrapper refuses other options, two local or two remote paths, a host that is
    # not of the session, a .. part and a glob. None of them asks.
    machine.succeed("rm /tmp/scp-approval-asked")
    for cmd in [
        "scp -o ProxyCommand=touch\\ /tmp/proxied once.txt ro-self:x",
        "scp -S /bin/sh once.txt ro-self:x",
        "scp once.txt other.txt",
        "scp ro-self:a ro-self:b",
        "scp once.txt localhost:x",
        "scp ro-self:../host-secret .",
        "scp 'ro-self:*' .",
    ]:
        status, out = machine.execute(shell(cmd + " 2>&1", flags=sc))
        assert status != 0, f"{cmd} did not fail: {out}"
    machine.fail("test -e /tmp/proxied || test -e /tmp/scp-approval-asked")
    # A raw SFTP client in the sandbox, with the ssh of scp and a request that a rule
    # allows (a download of the home): only reads in the home go through.
    raw = (
        "scp_settings=$(grep -o '/nix/store/[^ ]*scp.json' \"$(command -v scp)\")"
        " && openssh=$(dirname \"$(sed 's/.*\"scp\":\"\\([^\"]*\\)\".*/\\1/' \"$scp_settings\")\")"
        " && ssh_of_scp=$(sed 's/.*\"ssh\":\"\\([^\"]*\\)\".*/\\1/' \"$scp_settings\")"
        " && export AGENT_SANDBOX_SCP_REQUEST='"
        '{"host":"ro-self","direction":"Download","recursion":"Recursive","preserve":"Default",'
        f'"local":"{project}/raw","remote":"~"}}'
        "'"
        " && printf '%s\\n' '-rm host-secret' '-rename host-secret moved' '-chmod 777 host-secret'"
        " '-ln -s host-secret link' '-put once.txt put.txt' '-mkdir newdir' '-get /etc/passwd passwd'"
        " 'get host-secret raw-secret' > batch"
        " && \"$openssh/sftp\" -S \"$ssh_of_scp\" -b batch ro-self 2>&1; cat raw-secret"
    )
    out = machine.succeed(shell(raw, flags=sc))
    assert "host-secret-data" in out and "ermission denied" in out, f"the raw SFTP client: {out}"
    machine.succeed("test -e /home/alice/host-secret")
    machine.fail("test -e /home/alice/moved || test -e /home/alice/link || test -e /home/alice/put.txt || test -e /home/alice/newdir")
    machine.fail(f"test -e {project}/passwd")
    mode = machine.succeed("stat -c %a /home/alice/host-secret").strip()
    assert mode != "777", "the raw SFTP client changed the mode"
    # The checks of the start: a host of --scp without SFTP stops it, a host of
    # --ssh-linux without SFTP gets a warning and no scp. The home mode and --offline
    # do not take --scp.
    status, out = machine.execute(shell("echo started", flags="--scp ro-carol") + " 2>&1")
    assert status != 0 and "SFTP" in out and "started" not in out, f"--scp ro-carol did not stop the start: {status} {out}"
    out = machine.succeed(shell("echo started; ! scp once.txt ro-carol:x", flags="--ssh-linux ro-carol") + " 2>&1")
    assert "started" in out and "cannot use scp with ro-carol" in out, f"--ssh-linux ro-carol: {out}"
    status, out = machine.execute(shell("echo started", flags=f"--offline {sc}") + " 2>&1")
    assert status != 0 and "does not take" in out, f"--offline took --scp: {status} {out}"
    status, out = machine.execute(shell("echo started", mode="home", cwd="~", flags=sc) + " 2>&1")
    assert status != 0 and "does not take" in out, f"the home mode took --scp: {status} {out}"
    # --ssh-linux gives scp too. Without a flag, there is no scp to a host.
    machine.succeed(shell("! scp ro-self:scp-allowed/t x", flags="--ssh-linux ro-self"))
    asked = machine.succeed("cat /tmp/scp-approval-asked")
    assert asked == f"download ro-self:~/scp-allowed/t -> {project}/x\n", f"the dialog of scp with --ssh-linux asked: {asked!r}"
    machine.fail(shell("scp ro-self:scp-allowed/t x"))

with subtest("only a mode with --system reads /var/log, read-only"):
    machine.succeed("echo log-entry > /var/log/agent-sandbox-test.log && chmod 644 /var/log/agent-sandbox-test.log")
    machine.succeed("echo root-secret > /var/log/agent-sandbox-root.log && chmod 600 /var/log/agent-sandbox-root.log")
    machine.fail(shell("cat /var/log/agent-sandbox-test.log"))
    machine.succeed(shell("grep -q log-entry /var/log/agent-sandbox-test.log", flags="--system"))
    machine.fail(shell("cat /var/log/agent-sandbox-root.log", flags="--system"))
    machine.fail(shell("touch /var/log/agent-sandbox-write", flags="--system"))
    machine.succeed(shell("grep -q log-entry /var/log/agent-sandbox-test.log", mode="home", cwd="~"))
    machine.succeed("rm -f /var/log/agent-sandbox-test.log /var/log/agent-sandbox-root.log")

with subtest("shared MCP servers share one sandboxed daemon across agents and stop on last exit"):
    import json

    mcp_call = """
import json, os, subprocess, sys, time
hold = len(sys.argv) > 1 and sys.argv[1] == "hold"
p = subprocess.Popen(
    ["agent-mcp", "fake"],
    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
)
def send(msg):
    p.stdin.write(json.dumps(msg) + "\\n")
    p.stdin.flush()
send({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}})
line = p.stdout.readline()
if not line:
    raise RuntimeError(f"agent-mcp closed stdout; stderr={p.stderr.read()!r}")
init = json.loads(line)
assert "result" in init, init
send({"jsonrpc": "2.0", "method": "notifications/initialized"})
send({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "whoami", "arguments": {}}})
resp = json.loads(p.stdout.readline())
text = resp["result"]["content"][0]["text"]
if hold:
    open(".mcp-client1-ready", "w").write(text)
    while not os.path.exists(".mcp-client1-stop"):
        time.sleep(0.1)
else:
    print(text)
p.stdin.close()
p.wait(timeout=10)
"""
    machine.succeed(as_alice(f"cat > ~/project/.mcp_client.py <<'EOF'\n{mcp_call}\nEOF"))
    # Start client 1 in a background sandbox (detached from the test driver's pipes)
    # and wait until it has queried the daemon.
    machine.succeed(
        as_alice(
            "rm -f ~/project/.mcp-client1-ready ~/project/.mcp-client1-stop && "
            "cd ~/project && setsid -f agent-shell claude -- -c 'python3 .mcp_client.py hold' </dev/null >/tmp/mcp1.log 2>&1"
        )
    )
    try:
        machine.wait_until_succeeds("test -s /home/alice/project/.mcp-client1-ready", timeout=30)
    except Exception:
        print("mcp1.log:", machine.execute("cat /tmp/mcp1.log")[1])
        print("daemon.log:", machine.execute("cat /home/alice/.local/state/agent-sandbox/shared-mcp/fake-*/daemon.log")[1])
        raise
    info1 = json.loads(machine.succeed("cat /home/alice/project/.mcp-client1-ready"))

    # Start client 2 in a second sandbox while client 1 is still connected.
    info2 = json.loads(machine.succeed(shell("python3 .mcp_client.py")).strip())
    assert info1["instance_id"] == info2["instance_id"], f"clients used different daemons: {info1} vs {info2}"
    assert info1["workspace"] == "/home/alice/project", f"wrong workspace: {info1}"
    assert info1["can_read_ssh"] is False, f"daemon escaped sandbox: {info1}"

    # After client 2 exits, the daemon stays alive while client 1 holds its lease.
    state_glob = "/home/alice/.local/state/agent-sandbox/shared-mcp/fake-*"
    machine.succeed(f"test -f {state_glob}/daemon.pid")

    # Stop client 1. The daemon must stop at once when the last lease closes: in less
    # time than `stopWait` (scala/mains/AgentMcp.scala), after which a daemon that did
    # not stop gets SIGKILL.
    machine.succeed(as_alice("touch ~/project/.mcp-client1-stop"))
    machine.wait_until_succeeds(f"test ! -e {state_glob}/daemon.pid", timeout=4)

    # An interactive session with mode flags (Proc.foreground) and --ssh-linux must
    # not pass handoff variables to the peer MCP daemon.
    interactive_mcp = machine.succeed(
        as_alice(
            "cd ~/project && script -qec "
            + shlex.quote("fake-mode --nix --ssh-linux ro-self -- 'python3 .mcp_client.py'")
            + " /dev/null 2>&1"
        )
    )
    assert '"workspace": "/home/alice/project"' in interactive_mcp, f"interactive MCP failed: {interactive_mcp!r}"
    machine.wait_until_succeeds(f"test ! -e {state_glob}/daemon.pid", timeout=4)
    machine.succeed(as_alice("rm -f ~/project/.mcp_client.py ~/project/.mcp-client1-ready ~/project/.mcp-client1-stop"))

with subtest("interactive sessions print a copy-pasteable resume command"):
    import re

    uuid1 = "11111111-2222-3333-4444-555555555555"
    uuid2 = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"

    def run_tty(cmd: str, cwd: str = "~/project", stdin_text: str = "") -> str:
        return machine.succeed(
            as_alice(f"cd {cwd} && printf %s {shlex.quote(stdin_text)} | script -qec {shlex.quote(cmd)} /dev/null 2>&1")
        ).replace("\r\n", "\n")

    def assert_resume(out: str, expected: str) -> None:
        clean = re.sub(r"\x1b\[[0-9;]*m", "", out)
        assert "Resume with:\n" in clean, f"missing Resume with header in: {clean!r}"
        lines = [line.strip() for line in clean.splitlines()]
        assert expected in lines, f"expected {expected!r} in {lines!r}"

    def write_id(sid: str) -> str:
        return f'printf "%s\\n" {shlex.quote(sid)} > "$AGENT_SANDBOX_SESSION_FILE"'

    # agy-style equals join across default sandbox, mode, extra dir, and home mode.
    assert_resume(run_tty(f"fake {shlex.quote(write_id(uuid1))}"), f"fake --conversation={uuid1}")
    # Without a mode, the resume command names the mode sandbox.
    assert_resume(
        run_tty(f"fake-mode --nix -- {shlex.quote(write_id(uuid1))}"),
        f"fake-mode sandbox --nix -- --conversation={uuid1}",
    )
    assert_resume(
        run_tty(f"fake-mode sandbox --system --nix --ro /tmp/nix-dir-ro -- {shlex.quote(write_id(uuid1))}"),
        f"fake-mode sandbox --nix --system --ro /tmp/nix-dir-ro -- --conversation={uuid1}",
    )
    assert_resume(
        run_tty(f"fake-mode home -- {shlex.quote(write_id(uuid1))}", cwd="~"),
        f"fake-mode home -- --conversation={uuid1}",
    )

    # claude-style space join across profiles, aliases, modes, external, and unsandboxed.
    assert_resume(run_tty(f"profiled {shlex.quote(write_id(uuid2))}"), f"profiled --resume {uuid2}")
    assert_resume(run_tty(f"profiled-one {shlex.quote(write_id(uuid2))}"), f"profiled-one --resume {uuid2}")
    assert_resume(
        run_tty(f"profiled-mode --open -- {shlex.quote(write_id(uuid2))}"),
        f"profiled-mode sandbox --open -- --resume {uuid2}",
    )
    assert_resume(
        run_tty(f"profiled-two-mode --nix -- {shlex.quote(write_id(uuid2))}"),
        f"profiled-two-mode sandbox --nix -- --resume {uuid2}",
    )
    assert_resume(
        run_tty(f"profiled-external {shlex.quote(write_id(uuid2))}"),
        f"profiled-external --resume {uuid2}",
    )
    assert_resume(
        run_tty(f"profiled-mode unsandboxed -- {shlex.quote(write_id(uuid2))}", stdin_text="CONFIRM\n"),
        f"profiled-mode unsandboxed -- --resume {uuid2}",
    )

    # Reject non-UUID session IDs, symlinks, untouched files, and non-TTY invocations.
    out_invalid = run_tty(f"fake {shlex.quote(write_id('not-a-uuid; rm -rf /'))}")
    assert "Resume with:" not in out_invalid, f"printed resume for invalid ID: {out_invalid!r}"

    out_symlink = run_tty(
        f"fake {shlex.quote('rm -f \"$AGENT_SANDBOX_SESSION_FILE\" && ln -s /etc/hostname \"$AGENT_SANDBOX_SESSION_FILE\"')}"
    )
    assert "Resume with:" not in out_symlink, f"printed resume for symlink: {out_symlink!r}"

    out_empty = run_tty("fake true")
    assert "Resume with:" not in out_empty, f"printed resume when file untouched: {out_empty!r}"

    out_nontty = machine.succeed(
        as_alice("cd ~/project && fake 'printf \"%s\" \"${AGENT_SANDBOX_SESSION_FILE:-unset}\"' </dev/null")
    ).strip()
    assert out_nontty == "unset", f"expected AGENT_SANDBOX_SESSION_FILE unset without TTY, got: {out_nontty!r}"

    # Per-session files are cleaned up on exit.
    leftover = machine.succeed(
        as_alice("find ~/.local/share/agent-sandbox/home/.cache/agent-sandbox/sessions -mindepth 1 2>/dev/null || true")
    ).strip()
    assert leftover == "", f"session files left behind: {leftover!r}"

    # status-line.sh records session_id / conversation_id into AGENT_SANDBOX_SESSION_FILE without overwriting with empty.
    status_line_bin = machine.succeed(
        """
        cfg=$(grep -o '/nix/store/[^ ]*/claude\\.json' "$(command -v claude)")
        run=$(grep -o '/nix/store/[^" ]*-claude-run/bin/claude-run' "$cfg")
        claude_bin=$(grep -o '/nix/store/[^" ]*-claude/bin/claude' "$run")
        settings=$(grep -o '/nix/store/[^" ]*-claude-settings\\.json' "$claude_bin")
        grep -o '/nix/store/[^" ]*-agent-status-line/bin/agent-status-line' "$settings"
        """
    ).strip()
    assert re.match(r"^/nix/store/.*-agent-status-line/bin/agent-status-line$", status_line_bin), status_line_bin

    machine.succeed(
        as_alice(
            f"""
            f=$(mktemp)
            trap 'rm -f "$f"' EXIT
            line1=$(printf '%s' '{{"session_id":"{uuid1}","model":{{"display_name":"Claude"}},"cwd":"/home/alice/project"}}' | AGENT_SANDBOX_SESSION_FILE="$f" AGENT_SANDBOX_MODE=sandbox {shlex.quote(status_line_bin)})
            test "$(cat "$f")" = "{uuid1}"
            echo "$line1" | grep -q "sandbox"

            line2=$(printf '%s' '{{"conversation_id":"{uuid2}","model":{{"display_name":"Agy"}},"cwd":"/home/alice/project"}}' | AGENT_SANDBOX_SESSION_FILE="$f" AGENT_SANDBOX_MODE=nix {shlex.quote(status_line_bin)})
            test "$(cat "$f")" = "{uuid2}"
            echo "$line2" | grep -q "sandbox: nix"

            printf '%s' '{{"model":{{"display_name":"Claude"}},"cwd":"/home/alice/project"}}' | AGENT_SANDBOX_SESSION_FILE="$f" AGENT_SANDBOX_MODE=sandbox {shlex.quote(status_line_bin)} >/dev/null
            test "$(cat "$f")" = "{uuid2}"
            """
        )
    )

with subtest("a boss with --worker runs its worker outside the sandbox, in the project"):
    # After the subtest of ssh: the commands outside the sandbox need XDG_RUNTIME_DIR.
    def boss(script: str, mode: str = "", flags: str = "--worker mock", cwd: str = "~/project") -> str:
        return as_alice(f"cd {cwd} && fake-mode {mode} {flags} -- {shlex.quote(script)} 2>&1")

    machine.succeed(as_alice("mkdir -p ~/project/sub && rm -rf ~/project/.mock-worker"))

    # Without --worker, the sandbox has no agent-worker, and the boss cannot read the runs.
    machine.fail(as_alice("cd ~/project && fake 'command -v agent-worker'"))

    # Not with the home mode, --read-only or --offline, nor with a worker that the
    # settings do not have.
    for mode, flags, cwd, why in [
        ("home", "--worker mock", "~", "reads your home"),
        ("", "--read-only --worker mock", "~/project", "--read-only"),
        ("", "--offline --worker mock", "~/project", "--offline"),
        ("", "--worker not-a-worker", "~/project", "not-a-worker"),
    ]:
        out = machine.fail(boss("true", mode, flags, cwd))
        assert why in out, f"--worker {flags} in {mode or 'sandbox'}: {out}"

    # Two runs in one session, the second in the session of the first. A limit of turns
    # above the worker's, a second run while one goes on, and a run after the limit of
    # runs fail. A cancel stops a run.
    boss_script = r"""
set -eu
first=$(echo "first task" | agent-worker run)
printf '%s\n' "$first"
id=$(printf '%s\n' "$first" | sed -n 's/^Session: \([0-9a-f-]*\)\. .*/\1/p')
test -n "$id"
echo "second task" | agent-worker run --session "$id"
agent-worker status --json
if echo x | agent-worker run --max-turns 9 2>&1; then echo "a limit of turns above the worker's"; exit 1; fi
echo SLEEP | agent-worker start
if echo again | agent-worker start 2>&1; then echo "a second run while one goes on"; exit 1; fi
agent-worker cancel || true
echo fourth | agent-worker run
if echo fifth | agent-worker run 2>&1; then echo "a run after the limit of runs"; exit 1; fi
test ! -e ~/.local/state/agent-sandbox/workers
"""
    machine.succeed(as_alice(f"cat > ~/project/.boss.sh <<'EOF'\n{boss_script}\nEOF"))
    out = machine.succeed(boss("bash /home/alice/project/.boss.sh", cwd="~/project/sub"))
    for expected in [
        "Run 1 of mock: completed",
        "Session: 99999999-0000-0000-0000-000000000001.",
        "Run 2 of mock: completed",
        "--max-turns 9 is more than the limit",
        "Run 3 goes on",
        "Run 3 of mock: cancelled",
        "Run 4 of mock: completed",
        "maxRunsPerSession",
    ]:
        assert expected in out, f"{expected!r} not in the output of the boss: {out}"

    # The worker ran in the project, not in the boss's directory, with the preamble only
    # in a new session, with the limit of turns and the session of the settings, and
    # without the variables of agent-sandbox or agent-worker.
    def mock(name: str) -> str:
        return machine.succeed(as_alice(f"cat ~/project/.mock-worker/{name}")).strip()

    assert mock("cwd-1") == "/home/alice/project", mock("cwd-1")
    assert mock("prompt-1").startswith("PREAMBLE"), mock("prompt-1")
    assert mock("prompt-2") == "second task", mock("prompt-2")
    assert "--max-turns 5" in mock("args-1") and "--resume" not in mock("args-1"), mock("args-1")
    assert "--resume 99999999-0000-0000-0000-000000000001" in mock("args-2"), mock("args-2")
    for run in ["1", "2"]:
        assert mock(f"env-{run}") == "", mock(f"env-{run}")
        assert mock(f"agent-worker-{run}") == "", mock(f"agent-worker-{run}")
    machine.fail("pgrep -u alice -f 'sleep 600'")

    # Outside the sandbox, each run keeps its request, events and result.
    machine.succeed(as_alice(
        "cd ~/.local/state/agent-sandbox/workers/*/*/1"
        " && test -s request.json && test -s events.jsonl && grep -q Completed result.json"
    ))

    # When the session of the boss ends, its run stops.
    machine.succeed(as_alice("rm -rf ~/project/.mock-worker"))
    machine.succeed(boss("echo SLEEP | agent-worker start"))
    machine.wait_until_succeeds(
        as_alice("grep -l SessionEnded ~/.local/state/agent-sandbox/workers/*/*/1/result.json"), timeout=30
    )
    machine.fail("pgrep -u alice -f 'sleep 600'")
    machine.succeed(as_alice("rm -rf ~/project/.mock-worker ~/project/.boss.sh ~/project/sub"))
