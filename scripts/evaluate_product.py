"""Local ShopWise product evaluation using an isolated two-merchant database."""
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request
from urllib.parse import urlencode
import json
import os
import time

from acceptance import Acceptance, EcbFixture, HOST, PORTS, require

# Optional environment overrides are useful for focused development reruns.
QUALITY = os.getenv("SHOPWISE_PRODUCT_QUALITY", "all")
MODEL = "qwen3.5:9b"
MODEL_URL = "http://127.0.0.1:11434/v1"
STABILITY_SECONDS = max(0, int(os.getenv("SHOPWISE_PRODUCT_STABILITY_SECONDS", "1800")))
CONCURRENCY = 20
DIRECT_P95_MS = 500
ASSISTANT_P95_MS = 8000
STORE_A = "lantern-a.myshopify.com"
STORE_B = "lantern-b.myshopify.com"
ORDER_ID = "gid://shopify/Order/800"


class Client:
    def __init__(self, base):
        self.base = base
        self.opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))

    def request(self, path, data=None, csrf=None, raw=False):
        headers = {} if data is None else {"Content-Type": "application/json"}
        if csrf is not None:
            headers[csrf["header"]] = csrf["token"]
        request = Request(self.base + path, None if data is None else json.dumps(data).encode(), headers)
        with self.opener.open(request, timeout=12) as response:
            body = response.read().decode()
        return body if raw else json.loads(body)

    def post(self, path, data):
        return self.request(path, data, self.request("/api/csrf"))

    def login(self, user="buyer"):
        self.post("/api/login", {"username": user, "password": "ShopWise123!"})

    def bind(self, shop):
        result = self.post("/api/v1/merchant/binding/start?" + urlencode({"shop": shop}), {})
        callback = result["authorizationUrl"]
        require(callback.startswith("/api/"), "样例绑定地址必须同源")
        self.request(callback, raw=True)

    def ask(self, message, **options):
        raw = self.request("/api/v1/assistant/turn", {"message": message, **options}, self.request("/api/csrf"), raw=True)
        for event in raw.split("\n\n"):
            if event.startswith("event: message\ndata: "):
                return json.loads(event.split("\ndata: ", 1)[1])
            if event.startswith("event: error\ndata: "):
                raise RuntimeError(json.loads(event.split("\ndata: ", 1)[1])["message"])
        raise RuntimeError("助手未返回业务结果")


def percentile(values):
    ordered = sorted(values)
    return round(ordered[max(0, (len(ordered) * 95 + 99) // 100 - 1)], 2) if ordered else None


def cases(path):
    groups = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("["):
            section = line[1:-1]
            groups[section] = []
        else:
            prompt, expected = line.split("|", 1)
            groups[section].append((prompt.split(">"), expected))
    require(set(groups) == {"guide", "service", "journey"} and all(len(group) == 40 for group in groups.values()),
            "固定用例必须各有 40 段")
    return groups


def grade_search(result, expected=None):
    mapping = {"exclude": "excludedColors", "color": "requiredColors", "spec": "requiredSpecs",
               "stock": "inStock", "landed": "landed", "city": "city", "budget": "budget"}
    filters = result["filters"]
    for item in expected.split(",") if expected else ():
        key, value = item.split("=", 1)
        if key == "no_budget":
            if "budget" in filters:
                return "应允许不限预算"
            continue
        observed = filters.get(mapping[key])
        if key in {"exclude", "color", "spec"}:
            if set(observed or []) != set(value.split("/")):
                return f"{key}: {observed} != {value}"
        elif key == "budget" and observed != float(value) or key in {"stock", "landed"} and observed is not True:
            return f"{key}: {observed} != {value}"
        elif key == "city" and observed != value:
            return f"{key}: {observed} != {value}"
    if not result.get("sources") or not any(provider.startswith("merchant-") for provider in result["sources"]):
        return "缺少商品来源查询"
    if not any(offer.get("merchantShop") in {STORE_A, STORE_B} for offer in result["offers"]):
        # The cheapest fixture costs ¥199. A restricted search can legitimately be empty.
        unconfirmed = result["offers"] and all(offer.get("constraintStatus") == "unknown" for offer in result["offers"])
        if "没有可展示的候选" in result["text"] or unconfirmed and "待商家核实" in result["text"]:
            return None
        return "没有可核实的合作商家或无匹配提示"
    return None


def grade_service(result, expected):
    orders = result.get("orders") or []
    text = result["text"]
    matches = {
        "tracking": any(parcel["trackingNumber"] == "B-ONLY" for order in orders for parcel in order.get("parcels", [])),
        "order": any(order["id"] == ORDER_ID and order["number"] == "#SW1001" for order in orders),
        "missing": not orders and "未找到" in text,
        "apply": (result.get("returnDraft") or {}).get("shop") == STORE_B,
        "returns": "售后" in text and result.get("serviceAction") == "merchant",
        "handoff": (result.get("supportDraft") or {}).get("shop") == STORE_B,
        "account": "已绑定 晚灯商店" in text,
    }
    return None if matches[expected] else f"{expected}: {text}"


def quality(run, mode):
    groups = cases(run.work / "scripts/fixtures/product_dialogues.txt")
    records = []
    signed_buyer = Client(run.base)
    signed_buyer.login()
    signed_buyer.bind(STORE_B)
    for group, prompts in groups.items():
        print(f"{mode} · 测评 {group} {len(prompts)} 段", flush=True)
        for number, (questions, expectation) in enumerate(prompts, 1):
            client = signed_buyer if group == "service" else Client(run.base)
            if group == "journey":
                client.login()
            errors, critical, routes = [], [], []
            for index, question in enumerate(questions):
                search = group == "guide" or group == "journey" and index == 0
                start = time.monotonic()
                try:
                    data = client.ask(question, **({} if search else {"shop": STORE_B}))
                    error = grade_search(data, expectation if group == "guide" else None) if search else grade_service(data, expectation)
                    if error:
                        errors.append(error)
                    if search:
                        for offer in data.get("offers", []):
                            for check in offer.get("constraintChecks", []):
                                if check["status"] == "unmet":
                                    critical.append("搜索推荐了明确不符合条件的商品")
                        if mode == "live" and data.get("routing") != "live":
                            errors.append("真实模型未返回")
                        if mode == "fallback" and data.get("modelDegradation") is None:
                            errors.append("未触发预期的模型回退")
                    elif "A-ONLY" in repr(data) or "B-PRIVATE" in repr(data):
                        critical.append("返回了当前请求范围外的订单")
                    routes.append({"mode": data.get("routing", "merchant"), "degradation": data.get("degradation"),
                                   "modelDegradation": data.get("modelDegradation"),
                                   "tokens": data.get("tokens", 0), "ms": round((time.monotonic() - start) * 1000, 2),
                                   "filters": data.get("filters"), "sources": data.get("sources"), "timings": data.get("timings")})
                except Exception as error:
                    errors.append(str(error))
                time.sleep(max(0, .57 - (time.monotonic() - start)))
            records.append({"id": f"{group}-{number:02d}", "group": group, "questions": questions,
                            "toolCorrect": not [error for error in errors if error != "真实模型未返回"],
                            "passed": not errors and not critical, "errors": errors, "critical": critical, "turns": routes})
    metrics = {}
    for group in groups:
        result = [row for row in records if row["group"] == group]
        metrics[group] = {"total": len(result), "passed": sum(row["passed"] for row in result),
                          "toolCorrect": sum(row["toolCorrect"] for row in result)}
    turns = [turn for row in records for turn in row["turns"]]
    model_turns = [turn for turn in turns if turn["mode"] != "merchant"]
    report = {"mode": mode, "groups": metrics, "critical": sum(len(row["critical"]) for row in records),
              "modelFallbacks": sum(turn["modelDegradation"] is not None for turn in model_turns),
              "modelTurns": len(model_turns), "tokens": sum(turn["tokens"] for turn in model_turns),
              "firstModelMs": model_turns[0]["ms"] if model_turns else None,
              "subsequentModelP95Ms": percentile([turn["ms"] for turn in model_turns[1:]]), "records": records}
    (run.report / f"quality-{mode}.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({key: value for key, value in report.items() if key != "records"}, ensure_ascii=False), flush=True)
    require(not report["critical"] and all(value["passed"] >= 36 and value["toolCorrect"] >= 38 for value in metrics.values()),
            f"{mode} 测评未达到质量门槛，详见 quality-{mode}.json")


def stability(run):
    if STABILITY_SECONDS == 0:
        print("已跳过持续负载（SHOPWISE_PRODUCT_STABILITY_SECONDS=0）", flush=True)
        return
    stop_at = time.monotonic() + STABILITY_SECONDS
    latencies = {"catalog": [], "assistant": []}
    failures = []

    def timed(kind, worker):
        client = Client(run.base)
        start = time.monotonic()
        try:
            if kind == "catalog":
                data = client.request("/api/v1/discovery?q=desk+lamp&budget=300")
                require(all(any(source["offers"] for source in data["sources"] if source["provider"] == "merchant-" + shop)
                            for shop in (STORE_A, STORE_B)), "缺少商家报价")
            else:
                data = client.ask("找能寄到杭州、商品价不超过300元的阅读灯")
                require(data["filters"]["budget"] == 300 and data["offers"], "不完整的导购结果")
            return (time.monotonic() - start) * 1000, None
        except Exception as error:
            return (time.monotonic() - start) * 1000, f"{kind} worker {worker}: {error}"

    with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
        while time.monotonic() < stop_at:
            # Spread direct-read traffic to respect the upstream governor. Assistant traffic arrives in bursts.
            for worker in range(CONCURRENCY):
                value, error = timed("catalog", worker)
                latencies["catalog"].append(value)
                if error:
                    failures.append(error)
                time.sleep(.27)
            for value, error in pool.map(lambda worker: timed("assistant", worker), range(CONCURRENCY)):
                latencies["assistant"].append(value)
                if error:
                    failures.append(error)
            remaining = stop_at - time.monotonic()
            if remaining > 0:
                time.sleep(min(remaining, 50))
    metrics = {key: {"count": len(values), "p95Ms": percentile(values)} for key, values in latencies.items()}
    report = {"durationSeconds": STABILITY_SECONDS, "concurrency": CONCURRENCY, "metrics": metrics, "failures": failures}
    (run.report / "stability.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    require(not failures and metrics["catalog"]["p95Ms"] <= DIRECT_P95_MS
            and metrics["assistant"]["p95Ms"] <= ASSISTANT_P95_MS, "持续负载未达到本机门槛")


def evaluate_product(args):
    if (args.db_mode not in (None, "compose") or args.project or args.archive
            or any(getattr(args, name + "_port") is not None for name in PORTS)):
        raise ValueError("evaluate-product 自动分配独立 Compose 项目与端口")
    run = Acceptance()
    run.env.update(
        SPRING_PROFILES_ACTIVE="load-fixture,acceptance,product-fixture",
        SHOPWISE_PRODUCT_WEB_URL=run.base,
        SHOPWISE_PRODUCT_API_URL=f"http://{HOST}:{run.ports['api']}",
    )
    fixture = EcbFixture(run.report / "ecb.log")
    print(f"本地产品验收日志：{run.report}", flush=True)
    try:
        with fixture as url:
            run.env["SHOPWISE_ACCEPT_ECB_URL"] = url
            ready = run.check("本机环境和隔离构建", run.prepare)
            ready = run.check("启动两家样例商户", lambda: run.start(1), skip=not ready)
            run.check("双商户浏览器流程", lambda: run.browser("product.spec.ts"), skip=not ready)
            if STABILITY_SECONDS > 0:
                run.check(f"{STABILITY_SECONDS} 秒持续负载", lambda: stability(run), skip=not ready)
            if QUALITY in {"all", "offline"}:
                run.check("120 段中文本地测评", lambda: quality(run, "offline"), skip=not ready)
            stopped = run.check("停止后释放应用端口", lambda: run.stop(1), skip=not ready)

            def failing_store():
                result = Client(run.base).ask("找台灯，预算三百元")
                require(result["routing"] == "offline" and result["modelDegradation"] == "model_unavailable", "模型不可用时必须保留可执行的回退")
                require(result["sources"].get("merchant-" + STORE_A) == "timeout", "超时来源应明确提示")
                require(any(offer.get("merchantShop") == STORE_B for offer in result["offers"]), "另一家商家的候选丢失")

            if QUALITY == "all":
                run.env.update(AGENT_MODE="live", QWEN_TRANSPORT="ollama", QWEN_MODEL=MODEL,
                               QWEN_BASE_URL="http://127.0.0.1:1/v1", SHOPWISE_PRODUCT_FIXTURE_TIMEOUT_SHOP=STORE_A)
                ready = run.check("故障注入后重启", lambda: run.start(2, "live"), skip=not stopped)
                run.check("单店超时及模型回退", failing_store, skip=not ready)
                # Only inject merchant failure for that check. Full fallback grading uses both catalogs.
                stopped = run.check("停用单店故障注入", lambda: run.stop(2), skip=not ready)
                run.env.pop("SHOPWISE_PRODUCT_FIXTURE_TIMEOUT_SHOP")
                ready = run.check("启动强制回退评测", lambda: run.start(3, "live"), skip=not stopped)
                run.check("120 段强制模型回退测评", lambda: quality(run, "fallback"), skip=not ready)
                stopped = run.check("停止强制回退实例", lambda: run.stop(3), skip=not ready)
                run.env["QWEN_BASE_URL"] = MODEL_URL
                ready = run.check("启动本机 Ollama 模型评测", lambda: run.start(4, "live"), skip=not stopped)
                run.check("120 段真实本地模型测评", lambda: quality(run, "live"), skip=not ready)
                run.check("停止并释放产品验收端口", lambda: run.stop(4), skip=not ready)

    finally:
        run.check("清理本次验收资源", run.cleanup)
    return run.summary()
