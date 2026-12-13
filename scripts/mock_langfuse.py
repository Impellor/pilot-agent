"""本地 Mock Langfuse ingestion 端点：只为验证请求头、批次结构、事件字段。

不追求完整实现，只做三件事：
1. 收到 POST /api/public/ingestion 就把 Authorization 头和 body 落到文件，并打一行到 stderr；
2. 回一个 207，并把每个事件的 id/type 列进 successes，模拟部分成功的真实返回；
3. 便于断言「重试幂等」——同一个 id 会重复出现。
"""
import json
import os
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = int(os.environ.get("MOCK_PORT", "9098"))
OUT = os.path.abspath(os.environ.get("MOCK_OUT", "target/langfuse-capture.jsonl"))


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length).decode("utf-8")
        try:
            body = json.loads(raw)
        except Exception:
            body = {"_raw": raw}

        events = body.get("batch", []) if isinstance(body, dict) else []
        record = {
            "path": self.path,
            "auth": self.headers.get("Authorization", ""),
            "contentType": self.headers.get("Content-Type", ""),
            "eventCount": len(events),
            "events": events,
        }
        with open(OUT, "a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")
        sys.stderr.write("mock: captured %d events -> %s\n" % (len(events), OUT))
        sys.stderr.flush()

        resp = {"successes": [{"id": e.get("id"), "status": 201} for e in events], "errors": []}
        payload = json.dumps(resp).encode("utf-8")
        self.send_response(207)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        self.wfile.flush()

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    open(OUT, "w").close()
    sys.stderr.write("mock listening on %d, out=%s\n" % (PORT, OUT))
    sys.stderr.flush()
    HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
