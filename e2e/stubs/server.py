"""Stands in for services outside of the platform: a language model that follows a script, and a system with customers.

The model speaks the protocol of Anthropic. For each question it knows, ``plans.py`` says which tools it calls and how it words the
answer from their results. That tests everything around the model; whether a real one chooses well is what eval/ is for.
"""
import json
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

import plans

CUSTOMERS = [{"id": f"K{i}", "company": f"Customer {i:03}", "mail": f"info{i}@customer{i}.example", "city": ("Aarau", "Basel", "Chur")[i % 3], "revenue": 1000 * i} for i in range(1, 46)]


def answer(body):
    messages = body["messages"]
    asked = max(i for i, m in enumerate(messages) if m["role"] == "user" and text_of(m))
    question = text_of(messages[asked])
    results = [json.loads(re.sub(r"\n\[cut off.*", "", b["content"])) for m in messages[asked + 1:] if isinstance(m["content"], list)
               for b in m["content"] if b.get("type") == "tool_result"]
    plan = next((p for pattern, p in plans.PLANS if re.search(pattern, question, re.I)), None)
    if plan is None:
        return {"type": "text", "text": f"I have no script for: {question}"}
    run = plan(question)
    try:
        step = next(run)
        for result in results:
            step = run.send(result.get("data", result))
    except StopIteration as done:
        return {"type": "text", "text": done.value}
    return {"type": "tool_use", "id": f"toolu_{len(results)}", "name": step[0], "input": step[1]}


def text_of(message):
    if isinstance(message["content"], str):
        return message["content"]
    return "".join(b.get("text", "") for b in message["content"] if b.get("type") == "text")


class Handler(BaseHTTPRequestHandler):
    def reply(self, body, status=200):
        content = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path == "/customers":
            if self.headers.get("Authorization") != "Bearer crm-token":
                return self.reply({"error": "no access"}, 401)
            page = int(parse_qs(url.query).get("page", ["1"])[0])
            return self.reply({"data": CUSTOMERS[(page - 1) * 20:page * 20]})
        self.reply({"id": "scripted"} if url.path.startswith("/v1/models/") else {"status": "ok"})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        block = answer(body)
        self.reply({"id": "msg", "role": "assistant", "content": [block], "stop_reason": "tool_use" if block["type"] == "tool_use" else "end_turn",
                    "usage": {"input_tokens": len(json.dumps(body)) // 4, "output_tokens": len(json.dumps(block)) // 4}})

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 9000), Handler).serve_forever()
