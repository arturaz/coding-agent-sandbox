"""Slow and failing Streamable HTTP MCP server for the mcp-bridge VM test."""
import json
import os
import signal
import sys
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ["AGENT_MCP_PORT"])
SESSION_ID = str(uuid.uuid4())
PROTOCOL_VERSION = "2025-03-26"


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

    def _send_sse(self, payload):
        body = f"data: {json.dumps(payload)}\n\n".encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(body)))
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
                        "protocolVersion": PROTOCOL_VERSION,
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "slow-mcp", "version": "1.0"},
                    },
                },
                session_id=SESSION_ID,
            )
            return

        if method == "notifications/initialized" or req_id is None:
            self.send_response(202)
            self.end_headers()
            return

        if method == "tools/call":
            params = msg.get("params", {})
            tool = params.get("name", "")
            args = params.get("arguments", {})
            headers_seen = {
                "session_id": self.headers.get("Mcp-Session-Id"),
                "protocol_version": self.headers.get("MCP-Protocol-Version"),
            }
            if tool == "slow":
                delay = float(args.get("delay", 65))
                time.sleep(delay)
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {
                            "content": [
                                {
                                    "type": "text",
                                    "text": json.dumps(
                                        {"tool": "slow", **headers_seen}
                                    ),
                                }
                            ]
                        },
                    },
                )
            elif tool == "fast":
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {
                            "content": [
                                {
                                    "type": "text",
                                    "text": json.dumps(
                                        {"tool": "fast", **headers_seen}
                                    ),
                                }
                            ]
                        },
                    },
                )
            elif tool == "sse":
                self._send_sse(
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {
                            "content": [
                                {
                                    "type": "text",
                                    "text": json.dumps(
                                        {"tool": "sse", **headers_seen}
                                    ),
                                }
                            ]
                        },
                    }
                )
            elif tool == "fail_500":
                body = b"internal server error"
                self.send_response(500)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif tool == "fail_drop":
                self.close_connection = True
                return
            else:
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "error": {
                            "code": -32601,
                            "message": f"unknown tool: {tool}",
                        },
                    },
                )
            return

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
