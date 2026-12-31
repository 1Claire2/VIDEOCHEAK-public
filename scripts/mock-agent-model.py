"""Test-only OpenAI-compatible response for local module-five integration."""

import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        length = int(self.headers.get("Content-Length", "0"))
        if length > 2_000_000:
            self.send_error(413)
            return
        request = json.loads(self.rfile.read(length))
        content = request["messages"][-1]["content"]
        input_data = json.loads(content[0]["text"])
        candidate = input_data["candidate"]
        evidence_ids = candidate["evidenceIds"]
        decision = {
            "recommendation": "VIOLATION",
            "reason": "测试模型：候选包含联系方式和站外引导，请人工核对。",
            "ruleIds": ["AD_CONTACT", "AD_CTA"],
            "evidenceIds": evidence_ids[:2],
            "counterEvidenceIds": [],
            "exceptionConsidered": None,
            "unresolvedQuestions": [],
        }
        if "rescanResult" not in input_data:
            decision["recommendation"] = "REVIEW_REQUIRED"
            decision["requestRescan"] = {
                "startMs": candidate["contextStartMs"],
                "endMs": min(candidate["contextStartMs"] + 2000,
                             candidate["contextEndMs"]),
                "reason": "测试定向补查画面与上下文",
            }
        body = json.dumps({
            "choices": [{"message": {"content": json.dumps(decision)}}],
            "usage": {"prompt_tokens": 100, "completion_tokens": 50},
        }).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


ThreadingHTTPServer(("127.0.0.1", 8092), Handler).serve_forever()
