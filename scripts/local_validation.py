"""HTTP helpers for local commerce acceptance and reliability tests."""

from collections import Counter
from http.cookiejar import CookieJar
import json
import math
import urllib.error
import urllib.request
from uuid import uuid4


class Client:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}"
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler(),
                                                 urllib.request.HTTPCookieProcessor(CookieJar()))
        self.csrf = None

    def request(self, path, data=None):
        headers = {}
        if data is not None:
            self.csrf = self.csrf or self.get("/api/csrf")
            headers = {self.csrf["header"]: self.csrf["token"], "Content-Type": "application/json"}
        request = urllib.request.Request(self.base + path,
                                         data=None if data is None else json.dumps(data).encode("utf-8"),
                                         headers=headers)
        try:
            with self.opener.open(request, timeout=15) as response:
                return response.status, response.read().decode("utf-8")
        except urllib.error.HTTPError as failure:
            return failure.code, failure.read().decode("utf-8")

    def get(self, path):
        return self.json(path)

    def json(self, path, data=None):
        code, body = self.request(path, data)
        if code != 200:
            raise RuntimeError(f"HTTP_{code} {path}: {body[:150]}")
        return json.loads(body)

    def login(self, user="buyer"):
        identity = self.json("/api/login", {"username": user, "password": "ShopWise123!"})
        if identity["username"] != user:
            raise RuntimeError("fixture login returned a different identity")
        self.csrf = None
        return self

    def turn(self, message, shop="", **extra):
        request_id = str(uuid4())
        status, body = self.request("/api/v1/assistant/turn", {
            "message": message, "shopId": shop, "requestId": request_id, **extra,
        })
        if status != 200:
            raise RuntimeError(f"HTTP_{status}")
        for event in body.replace("\r\n", "\n").split("\n\n"):
            event_type = next((line[7:] for line in event.splitlines() if line.startswith("event: ")), "")
            if event_type in {"message", "error"}:
                data = [line[6:] for line in event.splitlines() if line.startswith("data: ")]
                if event_type == "error":
                    raise RuntimeError("SSE_ERROR")
                return json.loads("\n".join(data))
        raise RuntimeError("SSE_NO_MESSAGE")


def summarize(samples):
    valid = sorted(ms for ms, status in samples if status == "ok")
    def p95(values):
        return values[math.ceil(len(values) * .95) - 1] if values else None
    return {
        "requests": len(samples), "valid": len(valid), "statuses": dict(Counter(status for _, status in samples)),
        "p95_success_ms": p95(valid), "p95_all_ms": p95(sorted(ms for ms, _ in samples)),
    }


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def warm_ollama(model):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler())
    request = urllib.request.Request("http://127.0.0.1:11434/api/generate", headers={"Content-Type": "application/json"},
                                     data=json.dumps({"model": model, "prompt": "OK", "stream": False,
                                         "think": False, "keep_alive": "90m", "options": {"num_predict": 1}}).encode())
    with opener.open(request, timeout=90) as response:
        result = json.load(response)
    if not result.get("done"):
        raise RuntimeError("Ollama did not complete warm-up")
    return round(result.get("load_duration", 0) / 1_000_000, 1)
