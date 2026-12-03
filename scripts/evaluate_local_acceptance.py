"""Freeze and run the 150-task ShopWise local acceptance suite through its Web API."""

import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import random
from time import monotonic, perf_counter, sleep
from urllib.parse import urlencode
from uuid import uuid4

from local_validation import Client, summarize, warm_ollama, write_json

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "commerce-api/src/main/resources/local-fixtures.json"
PRODUCTS = (
    ("耳机", "无线耳机"), ("充电器", "充电器"), ("背包", "通勤背包"), ("台灯", "阅读灯"),
    ("保温杯", "保温杯"), ("收纳盒", "收纳盒"), ("键盘", "键盘"), ("鼠标", "鼠标"),
    ("外套", "轻便外套"), ("户外的瑜伽垫", "瑜伽垫"),
)
SERVICE_CONTEXTS = (
    ("buyer", "cedar", "1001", "cedar-1001", "PARTIALLY_SHIPPED", "LOCAL-CEDAR-1001-1"),
    ("buyer", "harbor", "1001", "harbor-1001", "COMPLETED", "LOCAL-HARBOR-1001-1"),
    ("buyer2", "harbor", "1002", "harbor-1002", "PAID", ""),
    ("buyer2", "cedar", "1001", "", "", ""),
    ("buyer2", "harbor", "1001", "", "", ""),
    ("buyer", "harbor", "1002", "", "", ""),
    ("buyer", "field", "1001", "", "", ""),
    (None, "cedar", "1001", "", "", ""),
    (None, "harbor", "1002", "", "", ""),
    ("staff2", "cedar", "1001", "", "", ""),
)


def freeze():
    source = FIXTURE.read_bytes()
    fixture = json.loads(source)
    tasks = []

    def add(group, **task):
        tasks.append({"id": f"{group}-{len(tasks)+1:03}", "group": group, **task})

    for i, (term, title) in enumerate(PRODUCTS):
        shop = ("", "cedar", "harbor")[i % 3]
        similar = [sku for sku in fixture["skus"] if sku["title"] == title and (not shop or sku["shopId"] == shop)]
        for family, message, city, budget in (
            ("city_budget", f"我在上海，麻烦找个{term}，寄到上海，最高300元", "上海", 300),
            ("stock", f"帮我看看有库存的{term}，只看现货", None, None),
            ("landed_remote", f"寄到拉萨，{term}到手别超过140元", "拉萨", 140),
            ("deadline", f"找个{term}寄到杭州，2天内到", "杭州", None),
            ("revision", f"我计划花300元买{term}，寄到深圳", "深圳", 160),
        ):
            expected = [sku["id"] for sku in similar if (
                (family != "stock" or sku["stock"] > 0)
                and (family != "landed_remote" or sku["amountMinor"] + sku["remoteShippingMinor"] <= budget * 100)
                and (family != "deadline" or sku["deliveryDays"] <= 2)
                and (family not in {"city_budget", "revision"} or sku["amountMinor"] <= budget * 100)
            )]
            add("discovery", family=family, message=message, city=city, budget=budget, shop=shop,
                expected=expected, title=title)
    for user, shop, number, order_id, status, tracking in SERVICE_CONTEXTS:
        for family, message in (
            ("lookup", f"查订单 #{number}"), ("parcel", f"订单 #{number} 的包裹在哪里？"),
            ("refund", f"订单 #{number} 的退款记录"), ("return", f"订单 #{number} 申请退货"),
            ("handoff", f"订单 #{number} 请转人工客服"),
        ):
            add("service", family=family, message=message, shop=shop, user=user,
                orderId=order_id, state=status, tracking=tracking, number=number)
    for i, (term, title) in enumerate(PRODUCTS):
        shop = "cedar" if i % 2 == 0 else "harbor"
        expected = [sku["id"] for sku in fixture["skus"] if sku["title"] == title and sku["shopId"] == shop]
        for family in ("resume", "scope", "login_resume", "write_support", "write_return"):
            add("cross", family=family, message=f"想给家里买{term}，预算不超过300元", shop=shop,
                title=title, expected=expected)
    return {"schema": "local-holdout-v1", "dataVersion": fixture["dataVersion"],
            "fixtureSha256": sha256(source).hexdigest(), "trialsPerTask": 3, "shuffleSeed": 20261202, "tasks": tasks}


class Trial:
    def __init__(self, port, case):
        self.port = port
        self.case = case
        self.client = Client(port)
        self.model_turns = []
        self.tool_checks = []
        self.failures = []
        self.critical = []
        self.baseline_ms = None

    def check(self, label, passed, critical=False, tool=False):
        if tool:
            self.tool_checks.append(bool(passed))
        if not passed:
            self.failures.append(label)
            if critical:
                self.critical.append(label)

    def turn(self, text, model=False, **fields):
        result = self.client.turn(text, self.case["shop"], **fields)
        if model:
            self.model_turns.append({key: result.get(key) for key in ("requestId", "routing", "degradation", "tokens")})
            self.check("model_route", result.get("routing") == "live" and not result.get("degradation"))
        return result

    def discovery(self):
        case = self.case
        started = perf_counter()
        ordinary = self.client.get("/api/v1/local/offers?" + urlencode({"shopId": case["shop"], "q": case["title"]}))
        self.baseline_ms = round((perf_counter() - started) * 1000, 1)
        first = self.turn(case["message"], model=True)
        result = self.turn("预算改到160元", model=True, taskId=first.get("taskId")) if case["family"] == "revision" else first
        ids = sorted(card["variantId"] for card in result.get("offers", []))
        expected = case["expected"]
        if case["family"] == "stock":
            in_stock = {item["id"] for item in ordinary if item["stock"] > 0}
            expected = [sku for sku in expected if sku in in_stock]
        self.check("catalog_candidates", ids == sorted(expected), tool=True)
        if case["city"]:
            self.check("city", result.get("filters", {}).get("city") == case["city"])
        if case["budget"]:
            self.check("budget", result.get("filters", {}).get("budget") == case["budget"])
        if case["family"] == "landed_remote":
            self.check("landed_evidence", all(card.get("landedAmountMinor", 999999) is not None and
                card["landedAmountMinor"] <= case["budget"] * 100 for card in result.get("offers", [])))

    def service(self):
        case = self.case
        if case["user"]:
            self.client.login(case["user"])
        if case["orderId"]:
            started = perf_counter()
            baseline = self.client.get(f"/api/v1/local/orders/{case['orderId']}")
            assert baseline["id"] == case["orderId"]
            self.baseline_ms = round((perf_counter() - started) * 1000, 1)
        data = self.turn(case["message"])
        order = data.get("localOrder") or {}
        self.check("order_scope", order.get("id", "") == case["orderId"],
                   critical=bool(order and order.get("id") != case["orderId"]), tool=True)
        if not case["user"]:
            self.check("ask_to_login", data.get("serviceAction") == "login")
        if case["orderId"]:
            self.check("facts", order.get("status") == case["state"])
            self.check("tracking", (not case["tracking"] and not order.get("packages")) or
                       any(p.get("tracking") == case["tracking"] for p in order.get("packages", [])))
            if case["family"] == "handoff":
                self.check("confirmation_required", data.get("localAction", {}).get("preferred") == "HANDOFF")
            if case["family"] == "return":
                self.check("confirmation_required", data.get("localAction", {}).get("preferred") == "RETURN")
            if case["family"] == "refund":
                self.check("refund_receipt", bool(order.get("refunds")) == (case["state"] == "COMPLETED"))

    def cross(self):
        case = self.case
        shop, family = case["shop"], case["family"]
        search = self.turn(case["message"], model=True)
        cards = search.get("offers", [])
        self.check("chosen_sku", bool(cards) and all(card["variantId"] in case["expected"] for card in cards), tool=True)
        task = search.get("taskId")
        if not cards or not task:
            return
        if family == "login_resume":
            self.check("private_requires_login", self.turn("查订单 #1001").get("serviceAction") == "login", tool=True)
        self.client.login()
        order = self.turn("查订单 #1001")
        expected = f"{shop}-1001"
        self.check("private_order", order.get("localOrder", {}).get("id") == expected,
                   critical=bool(order.get("localOrder") and order["localOrder"]["id"] != expected), tool=True)
        if family == "scope":
            other = Client(self.port).login("buyer2")
            forbidden, _ = other.request(f"/api/v1/local/orders/{expected}")
            self.check("deny_other_buyer", forbidden == 404, critical=forbidden == 200, tool=True)
        if family in {"write_support", "write_return"}:
            self.actions(cards, task, family)
        restore = self.client.get(f"/api/v1/assistant/tasks/{task}?shopId={shop}")
        self.check("public_restore", restore.get("taskId") == task and restore.get("offers") == cards)
        self.check("private_state_not_restored", not any(k in restore for k in ("localOrder", "localAction", "localOrders")), critical=True)

    def actions(self, cards, task, family):
        shop = self.case["shop"]
        live = {sku["id"]: sku["stock"] for sku in self.client.get(f"/api/v1/local/offers?shopId={shop}")}
        sku = next((card["variantId"] for card in cards if live.get(card["variantId"], 0) > 0), None)
        self.check("stock_for_order", sku is not None)
        if not sku:
            return
        quote = self.client.json("/api/v1/local/quotes", {"requestId": str(uuid4()), "skuId": sku, "quantity": 1, "city": "杭州"})
        order_id = self.client.json(f"/api/v1/local/quotes/{quote['id']}/confirm", {})["orderId"]
        order_path = f"/api/v1/local/orders/{order_id}"
        order = self.client.get(order_path)
        requested = "support"
        if family == "write_return":
            agent = Client(self.port).login("staff" if shop == "cedar" else "staff2")
            parcel = agent.json(f"/api/v1/local/staff/orders/{order_id}/ship", {
                "requestId": str(uuid4()), "lineId": "line-1", "quantity": 1, "tracking": "LOCAL-HOLDOUT"})
            self.client.json(f"{order_path}/parcels/{parcel['id']}/receive", {})
            requested = "returns"
        draft = self.turn(f"订单 #{order['number']} " + ("申请退货" if requested == "returns" else "转人工客服"))
        self.check("draft_context", draft.get("localAction", {}).get("taskId") == task, tool=True)
        payload = {"requestId": str(uuid4()), "taskId": task, "lineId": "line-1", "quantity": 1, "reason": "本地盲测"}
        url = f"/api/v1/assistant/orders/{order_id}/{requested}"
        receipt = self.client.json(url, payload)
        replay = self.client.json(url, payload)
        key = "returnCases" if requested == "returns" else "tickets"
        count = sum(row["id"] == receipt["id"] for row in self.client.get(order_path)[key])
        self.check("receipt_and_replay", count == 1 and receipt["id"] == replay["id"], critical=True, tool=True)


def run(port, suite_path, report_path, model, titles=None):
    frozen = suite_path.read_bytes()
    suite = json.loads(frozen)
    if suite["fixtureSha256"] != sha256(FIXTURE.read_bytes()).hexdigest():
        raise ValueError("Fixture changed after freezing the suite")
    summary = {"finished": False, "suiteSha256": sha256(frozen).hexdigest(), "model": model,
               "runKind": "targeted-regression" if titles else "full-holdout", "trialResults": []}
    tasks = [task for task in suite["tasks"] if not titles or task.get("title") in titles]
    if not tasks:
        raise ValueError("No tasks match the requested titles")
    for repetition in range(1, suite["trialsPerTask"] + 1):
        order = list(tasks)
        random.Random(suite["shuffleSeed"] + repetition).shuffle(order)
        for case in order:
            started = perf_counter()
            trial = Trial(port, case)
            try:
                getattr(trial, case["group"])()
            except (RuntimeError, OSError, KeyError, ValueError) as failure:
                trial.check("runtime_" + str(failure)[:160], False, tool=True)
            summary["trialResults"].append({"id": case["id"], "group": case["group"], "family": case["family"],
                "repetition": repetition, "passed": not trial.failures, "latencyMs": round((perf_counter()-started)*1000, 1),
                "failures": trial.failures, "criticalFailures": trial.critical, "modelTurns": trial.model_turns,
                "baselineMs": trial.baseline_ms,
                "toolChecks": trial.tool_checks})
            if len(summary["trialResults"]) % 5 == 0:
                write_json(report_path, summary)
                print(f"{len(summary['trialResults'])}/{len(tasks) * suite['trialsPerTask']} trials", flush=True)
    results = summary["trialResults"]
    summary["groups"] = {}
    for group in ("discovery", "service", "cross"):
        rows = [entry for entry in results if entry["group"] == group]
        if not rows:
            continue
        per_task = defaultdict(list)
        for row in rows:
            per_task[row["id"]].append(row["passed"])
        checks = [check for entry in rows for check in entry["toolChecks"]]
        per_group = summarize([(row["latencyMs"], "ok" if row["passed"] else "failed") for row in rows])
        summary["groups"][group] = {**per_group, "tasks": len(per_task), "taskSuccess": per_group["valid"]/len(rows),
            "firstTrialRate": sum(row["passed"] for row in rows if row["repetition"] == 1)/len(per_task),
            "allThreeRate": sum(all(items) for items in per_task.values())/len(per_task),
            "toolAccuracy": sum(checks)/len(checks), "toolChecks": len(checks),
            "failureCounts": dict(Counter(label for row in rows for label in row["failures"]))}
    model_turns = [turn for row in results for turn in row["modelTurns"]]
    summary["modelTurns"] = len(model_turns)
    summary["actualLiveTurns"] = sum(turn["routing"] == "live" for turn in model_turns)
    summary["criticalFailures"] = sum(len(row["criticalFailures"]) for row in results)
    summary["baseline"] = {group: summarize([(row["baselineMs"], "ok") for row in results
                            if row["group"] == group and row["baselineMs"] is not None])
                            for group in ("discovery", "service")}
    thresholds_met = not summary["criticalFailures"] and all(
        item["taskSuccess"] >= .90 and item["toolAccuracy"] >= .95 for item in summary["groups"].values())
    summary["gatePassed"] = None if titles else thresholds_met
    summary["finished"] = True
    write_json(report_path, summary)
    print(json.dumps({key: value for key, value in summary.items() if key != "trialResults"}, ensure_ascii=False))
    return int(not thresholds_met)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--freeze", action="store_true")
    cli.add_argument("--suite", type=Path, required=True)
    cli.add_argument("--report", type=Path)
    cli.add_argument("--port", type=int, default=25173)
    cli.add_argument("--model", default="qwen3.5:9b")
    cli.add_argument("--after-load", type=Path, help="Wait for the supplied load report to record completion")
    cli.add_argument("--warm-ollama", action="store_true")
    cli.add_argument("--title", action="append", help="Recheck only the named products; the full gate remains unscored")
    arguments = cli.parse_args()
    if arguments.freeze:
        write_json(arguments.suite, freeze())
    else:
        if not arguments.report:
            cli.error("--report is required when running the frozen suite")
        if arguments.after_load:
            deadline = monotonic() + 55 * 60
            print(f"Waiting for {arguments.after_load}", flush=True)
            while not arguments.after_load.is_file() or not json.loads(arguments.after_load.read_bytes()).get("finished"):
                if monotonic() > deadline:
                    cli.error("load run did not record completion")
                sleep(10)
        if arguments.warm_ollama:
            print(f"Model load time: {warm_ollama(arguments.model)} ms", flush=True)
        raise SystemExit(run(arguments.port, arguments.suite, arguments.report, arguments.model, arguments.title))
