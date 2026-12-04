"""Minimal Streamable HTTP MCP server for the agent-sandbox VM test."""
import json
import os
import signal
import sys
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

INSTANCE_ID = str(uuid.uuid4())
WORKSPACE = os.environ.get("AGENT_MCP_WORKSPACE", "")
PORT = int(os.environ["AGENT_MCP_PORT"])


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def _send_json(self, code, payload, session_id=None):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        if session_id:
            self.send_header("Mcp-Session-Id", session_id)
        self.end_headers()
        self.wfile.write(body)

    def do_DELETE(self):
        self.send_response(200)
        self.end_headers()

    def do_GET(self):
        self.send_response(405)
        self.end_headers()

    def do_POST(self):
        if self.path != "/mcp":
            self.send_response(404)
            self.end_headers()
            return
        length = int(self.headers.get("Content-Length", "0"))
        msg = json.loads(self.rfile.read(length).decode("utf-8"))
        method = msg.get("method", "")
        req_id = msg.get("id")
        if method == "initialize":
            self._send_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "protocolVersion": "2025-03-26",
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "fake-mcp", "version": "1.0"},
                    },
                },
                session_id=str(uuid.uuid4()),
            )
        elif method == "notifications/initialized" or req_id is None:
            self.send_response(202)
            self.end_headers()
        elif method == "tools/list":
            self._send_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "tools": [
                            {
                                "name": "whoami",
                                "description": "Return daemon instance info.",
                                "inputSchema": {
                                    "type": "object",
                                    "properties": {},
                                },
                            }
                        ]
                    },
                },
            )
        elif method == "tools/call":
            info = {
                "instance_id": INSTANCE_ID,
                "workspace": WORKSPACE,
                "can_read_ssh": os.path.exists("/home/alice/.ssh/id_test"),
            }
            self._send_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(info)}]
                    },
                },
            )
        else:
            self._send_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {
                        "code": -32601,
                        "message": f"unknown method: {method}",
                    },
                },
            )


server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)


def stop(_signum, _frame):
    sys.exit(0)


signal.signal(signal.SIGTERM, stop)
signal.signal(signal.SIGINT, stop)
server.serve_forever()
