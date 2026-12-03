# The checks of nono-fallback.nix. Each `run` is one nono session. `asked` gives the
# requests that the webhook got since the last call.
import json
import shlex

start_all()
server.wait_for_unit("nginx.service")
machine.wait_for_unit("approval-webhook.service")
machine.wait_for_file("/run/approve/sock")


def run(script: str, answer: str = "allow_session") -> list[str]:
    """The HTTP status of each curl in `script`, in one nono session."""
    machine.succeed(f"echo {answer} > /tmp/answer")
    out = machine.succeed(
        f"cd /tmp && nono run --profile /etc/nono-fallback.json -- sh -c {shlex.quote(script)} 2>/dev/null"
    )
    return out.split()


def asked() -> list[dict]:
    out = machine.succeed("cat /tmp/asked 2>/dev/null || true; rm -f /tmp/asked")
    return [json.loads(line) for line in out.splitlines()]


def curl(url: str, *args: str) -> str:
    """A curl that prints its HTTP status (000 when it got none)."""
    return f"curl -s -o /dev/null -w '%{{http_code}}\\n' {' '.join(args)} {url} || true; "


with subtest("a listed domain keeps its tunnel: the client sees the server's certificate"):
    no_nono_ca = "--cacert /etc/ssl/certs/ca-bundle.crt"
    assert run(curl("https://plain.test/a", no_nono_ca)) == ["200"]
    assert asked() == []

with subtest("a listed domain with request rules keeps its rules, and does not ask"):
    assert run(curl("https://rules.test/ok/x") + curl("https://rules.test/no")) == ["200", "403"]
    assert asked() == []

with subtest("another domain asks with the method and the path, for each method"):
    statuses = run(
        curl("https://unlisted.test/a") + curl("https://unlisted.test/b") + curl("https://unlisted.test/a", "-X POST")
    )
    assert statuses == ["200", "200", "200"], statuses
    requests = asked()
    got = [(r["capability_type"], r["upstream"], r["method"], r["path"]) for r in requests]
    assert got == [
        ("endpoint", "https://unlisted.test", "GET", "/a"),
        ("endpoint", "https://unlisted.test", "POST", "/a"),
    ], got

with subtest("a denial for the session asks once, a plain denial each time"):
    assert run(curl("https://other.test/a") + curl("https://other.test/b"), answer="deny_session") == ["403", "403"]
    assert len(asked()) == 1
    assert run(curl("https://other.test/a") + curl("https://other.test/b"), answer="denied") == ["403", "403"]
    assert len(asked()) == 2

with subtest("another port of another domain is not open: it asks about the connection"):
    run(curl("https://unlisted.test:8443/"), answer="denied")
    requests = asked()
    assert [(r["capability_type"], r["host"], r["port"]) for r in requests] == [
        ("network", "unlisted.test", 8443)
    ], requests
