# A stand-in for agent-approve in nono-fallback.nix: socat runs it for each request
# of nono's approval webhook. It adds the request's body to the file in argv[1], and
# answers with the decision in the file in argv[2] (`allow_session` without it).
import json
import sys

head = b""
while not head.endswith(b"\r\n\r\n"):
    byte = sys.stdin.buffer.read(1)
    if not byte:
        sys.exit(0)
    head += byte

length = 0
for line in head.decode("latin-1").split("\r\n"):
    if line.lower().startswith("content-length:"):
        length = int(line.split(":", 1)[1])

body = json.loads(sys.stdin.buffer.read(length))
with open(sys.argv[1], "a") as asked:
    asked.write(json.dumps(body["request"]) + "\n")

try:
    with open(sys.argv[2]) as answer:
        decision = answer.read().strip()
except FileNotFoundError:
    decision = "allow_session"

out = json.dumps({"decision": decision})
sys.stdout.write(
    f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {len(out)}\r\nConnection: close\r\n\r\n{out}"
)
sys.stdout.flush()
