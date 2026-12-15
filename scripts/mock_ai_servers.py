"""引航项目本地 Mock 服务：OpenAI 兼容网关 + Ollama embedding。

用途：验证 Spring AI 的 ChatClient / EmbeddingModel 调用链路（鉴权头、消息结构、
response_format、批量请求、维度校验、失败降级），不依赖真实模型与 API Key。

用法：
    python scripts/mock_ai_servers.py
    # 另开终端
    PILOT_LLM_MODE=openai PILOT_LLM_API_KEY=mock-key \
    PILOT_LLM_BASE_URL=http://127.0.0.1:11500/v1 \
    PILOT_EMBED_MODE=ollama PILOT_EMBED_DIM=8 \
    PILOT_EMBED_BASE_URL=http://127.0.0.1:11501 \
    java -jar target/pilot-0.1.0.jar

环境变量：MOCK_OPENAI_PORT（默认 11500）、MOCK_OLLAMA_PORT（默认 11501）、
MOCK_EMBED_DIM（默认 8，需与 PILOT_EMBED_DIM 一致）、MOCK_LOG（默认脚本同目录 mock-requests.log）。
"""
import hashlib
import json
import math
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
LOG = os.environ.get("MOCK_LOG", os.path.join(HERE, "mock-requests.log"))
OPENAI_PORT = int(os.environ.get("MOCK_OPENAI_PORT", "11500"))
OLLAMA_PORT = int(os.environ.get("MOCK_OLLAMA_PORT", "11501"))
EMBED_DIM = int(os.environ.get("MOCK_EMBED_DIM", "8"))


def log(tag, body):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(tag + " " + json.dumps(body, ensure_ascii=False)[:600] + "\n")


def read_body(h):
    te = (h.headers.get("Transfer-Encoding") or "").lower()
    if "chunked" in te:
        data = b""
        while True:
            line = h.rfile.readline().strip()
            size = int(line.split(b";")[0], 16)
            if size == 0:
                h.rfile.readline()
                break
            data += h.rfile.read(size)
            h.rfile.read(2)
        return data.decode("utf-8")
    n = int(h.headers.get("Content-Length", "0"))
    return h.rfile.read(n).decode("utf-8")


def pick_scene(text):
    """按用户原话里的关键词返回场景；故意保持「宁缺毋滥」，模糊说法返回 UNKNOWN 让系统追问。"""
    t = text or ""
    if any(k in t for k in ("投资", "股权", "增资", "外债", "分红", "利润汇出", "资本")):
        return "CAPITAL", "mock 模型判断为资本项下"
    if any(k in t for k in ("服务", "咨询", "云", "订阅", "软件", "广告", "授权", "佣金", "技术服务费")):
        return "SERVICE_TRADE", "mock 模型判断为服务贸易"
    if any(k in t for k in ("货物", "进口", "出口", "报关", "提单", "货款", "采购", "设备", "原材料", "备件")):
        return "GOODS_TRADE", "mock 模型判断为货物贸易"
    return "UNKNOWN", "mock 模型无法识别场景"


class OpenAI(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_POST(self):
        raw = read_body(self)
        body = json.loads(raw) if raw else {}
        log("OPENAI " + self.path + " auth=" + str(self.headers.get("Authorization")), body)
        msgs = body.get("messages") or []
        user_text = ""
        for m in msgs:
            if m.get("role") == "user":
                user_text = m.get("content") if isinstance(m.get("content"), str) else json.dumps(m.get("content"), ensure_ascii=False)
        scene, reason = pick_scene(user_text)
        content = json.dumps({"scene": scene, "amount": 128000, "currency": "USD",
                              "confidence": 0.92 if scene != "UNKNOWN" else 0.3,
                              "reason": reason}, ensure_ascii=False)
        resp = {
            "id": "chatcmpl-mock-1", "object": "chat.completion", "created": 1765770000,
            "model": body.get("model", "gpt-4o-mini"),
            "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 120, "completion_tokens": 24, "total_tokens": 144},
        }
        out = json.dumps(resp, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)


class Ollama(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_POST(self):
        raw = read_body(self)
        body = json.loads(raw) if raw else {}
        log("OLLAMA " + self.path, body)
        inputs = body.get("input", [])
        if isinstance(inputs, str):
            inputs = [inputs]
        embs = []
        for t in inputs:
            h = hashlib.sha256(t.encode("utf-8")).digest()
            v = [((h[i] % 200) - 100) / 100.0 for i in range(EMBED_DIM)]
            norm = math.sqrt(sum(x * x for x in v)) or 1.0
            embs.append([x / norm for x in v])
        resp = {"model": body.get("model", "bge-m3"), "embeddings": embs, "prompt_eval_count": 12}
        out = json.dumps(resp).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)


def serve(port, handler):
    ThreadingHTTPServer(("127.0.0.1", port), handler).serve_forever()


if __name__ == "__main__":
    print(f"mock OpenAI  -> http://127.0.0.1:{OPENAI_PORT}/v1  (log: {LOG})")
    print(f"mock Ollama  -> http://127.0.0.1:{OLLAMA_PORT}        (embedding dim={EMBED_DIM})")
    threading.Thread(target=serve, args=(OPENAI_PORT, OpenAI), daemon=True).start()
    serve(OLLAMA_PORT, Ollama)
