import shlex


def as_alice(cmd: str) -> str:
    return f"su - alice -c {shlex.quote(cmd)}"


def shell(cmd: str) -> str:
    return as_alice(f"cd ~/project && agent-shell claude -- -c {shlex.quote(cmd)}")


machine.wait_for_unit("multi-user.target")
# The sockets of the commands outside the sandbox are in XDG_RUNTIME_DIR. `su -`
# does not set it: thus a runtime directory from systemd, and the variable in the
# login shell.
machine.succeed("loginctl enable-linger alice")
machine.wait_for_unit("user@1000.service")
machine.succeed(as_alice("echo 'export XDG_RUNTIME_DIR=/run/user/1000' >> ~/.profile"))
machine.succeed(as_alice("mkdir -p ~/project && cd ~/project && git init -q"))

driver = """
import json, select, subprocess, sys

stderr_file = open("/tmp/mcp_stderr.log", "w+")
p = subprocess.Popen(
    ["agent-mcp", "slow"],
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=stderr_file,
    text=True,
)


def read_stderr():
    stderr_file.flush()
    stderr_file.seek(0)
    return stderr_file.read()


def send(msg):
    p.stdin.write(json.dumps(msg) + "\\n")
    p.stdin.flush()


def recv(timeout=15):
    ready, _, _ = select.select([p.stdout], [], [], timeout)
    if not ready:
        p.kill()
        raise RuntimeError(f"timed out after {timeout}s waiting for stdout; stderr={read_stderr()!r}")
    line = p.stdout.readline()
    if not line:
        raise RuntimeError(f"agent-mcp closed stdout; stderr={read_stderr()!r}")
    return json.loads(line)


# 1. Initialize and send the initialized notification.
print("step 1: initialize", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "t", "version": "1"},
        },
    }
)
init = recv()
print(f"init ok: {init}", file=sys.stderr, flush=True)
assert init["id"] == 1 and "result" in init, f"bad init: {init}"
send({"jsonrpc": "2.0", "method": "notifications/initialized"})

# 2. Send a slow call (headers delayed past default HTTP timeouts) and a fast call
#    in parallel. The fast call must answer first, then the slow call.
print("step 2: slow + fast", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 2,
        "method": "tools/call",
        "params": {"name": "slow", "arguments": {"delay": 65}},
    }
)
send(
    {
        "jsonrpc": "2.0",
        "id": 3,
        "method": "tools/call",
        "params": {"name": "fast", "arguments": {}},
    }
)

first = recv()
print(f"fast ok: {first}", file=sys.stderr, flush=True)
assert first["id"] == 3, f"expected fast call (id 3) first, got: {first}"
fast_info = json.loads(first["result"]["content"][0]["text"])
assert fast_info["tool"] == "fast", fast_info
assert fast_info["session_id"], f"missing Mcp-Session-Id header: {fast_info}"
assert fast_info["protocol_version"] == "2025-03-26", f"wrong protocol version header: {fast_info}"

# 3. While the slow call is still running, check HTTP 500, dropped connection, SSE,
#    and a follow-up fast call. Each failure must return -32603 for its own id while
#    the bridge keeps answering.
print("step 3a: fail_500", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 4,
        "method": "tools/call",
        "params": {"name": "fail_500", "arguments": {}},
    }
)
err_500 = recv()
print(f"fail_500 ok: {err_500}", file=sys.stderr, flush=True)
assert err_500["id"] == 4, f"expected id 4, got: {err_500}"
assert err_500["error"]["code"] == -32603, f"expected -32603 for HTTP 500, got: {err_500}"

print("step 3b: fail_drop", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 5,
        "method": "tools/call",
        "params": {"name": "fail_drop", "arguments": {}},
    }
)
err_drop = recv()
print(f"fail_drop ok: {err_drop}", file=sys.stderr, flush=True)
assert err_drop["id"] == 5, f"expected id 5, got: {err_drop}"
assert err_drop["error"]["code"] == -32603, f"expected -32603 for dropped conn, got: {err_drop}"

print("step 3c: sse", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 6,
        "method": "tools/call",
        "params": {"name": "sse", "arguments": {}},
    }
)
sse_resp = recv()
print(f"sse ok: {sse_resp}", file=sys.stderr, flush=True)
assert sse_resp["id"] == 6, f"expected id 6, got: {sse_resp}"
sse_info = json.loads(sse_resp["result"]["content"][0]["text"])
assert sse_info["tool"] == "sse", sse_info

print("step 3d: fast after errors", file=sys.stderr, flush=True)
send(
    {
        "jsonrpc": "2.0",
        "id": 7,
        "method": "tools/call",
        "params": {"name": "fast", "arguments": {}},
    }
)
after_err = recv()
print(f"fast2 ok: {after_err}", file=sys.stderr, flush=True)
assert after_err["id"] == 7, f"expected id 7, got: {after_err}"
assert json.loads(after_err["result"]["content"][0]["text"])["tool"] == "fast", after_err

# 4. Now wait for the slow call's answer.
print("step 4: waiting for slow", file=sys.stderr, flush=True)
slow_resp = recv(timeout=80)
print(f"slow ok: {slow_resp}", file=sys.stderr, flush=True)
assert slow_resp["id"] == 2, f"expected slow call (id 2), got: {slow_resp}"
slow_info = json.loads(slow_resp["result"]["content"][0]["text"])
assert slow_info["tool"] == "slow", slow_info
assert slow_info["session_id"] == fast_info["session_id"], f"session changed: {slow_info} vs {fast_info}"

p.stdin.close()
rc = p.wait(timeout=15)
assert rc == 0, f"agent-mcp exited with {rc}; stderr={read_stderr()!r}"
print("ALL_OK")
"""

machine.succeed(as_alice(f"cat > ~/project/.mcp_bridge_test.py <<'EOF'\n{driver}\nEOF"))

with subtest("slow call, parallel call, SSE, and error recovery"):
    try:
        out = machine.succeed(shell("python3 .mcp_bridge_test.py"))
    except Exception:
        print("daemon.log:", machine.execute("cat /home/alice/.local/state/agent-sandbox/shared-mcp/slow-*/daemon.log 2>&1")[1])
        print("proxy.log:", machine.execute("cat /home/alice/.local/share/agent-sandbox/home/.local/state/agent-sandbox/shared-mcp/slow-*/proxy.log 2>&1")[1])
        raise
    assert "ALL_OK" in out, f"unexpected output: {out!r}"
    # proxy.log holds the bridge's log lines (inside the sandbox, $HOME is the agents' home).
    proxy_log = machine.succeed(
        "cat /home/alice/.local/share/agent-sandbox/home/.local/state/agent-sandbox/shared-mcp/slow-*/proxy.log"
    )
    assert "started." in proxy_log and "stopped." in proxy_log, f"unexpected proxy.log: {proxy_log!r}"
