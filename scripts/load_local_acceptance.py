"""Sustained mixed-load test for ShopWise against a running localhost stack."""

import argparse
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
import threading
import time

from local_validation import Client, summarize, warm_ollama, write_json


def operation(client, i):
    if i < 6:
        text = ("帮我找寄到杭州的耳机，预算300元", "选个300元以内的充电器", "找个背包，预算300元")[i % 3]
        result = client.turn(text, "cedar")
        if result.get("routing") != "live" or result.get("degradation"):
            return result.get("degradation") or "unexpected_model_route"
        if result.get("status") != "ok" or not result.get("offers"):
            return "no_valid_offer"
        return "ok" if all(offer["shopId"] == "cedar" for offer in result["offers"]) else "wrong_shop"
    if i < 14:
        result = client.turn("查订单 #1001 的物流", "cedar")
        order = result.get("localOrder", {})
        return "ok" if order.get("id") == "cedar-1001" and len(order.get("packages", [])) == 2 else "wrong_order"
    result = client.get("/api/v1/local/offers?shopId=cedar&q=electronics-01-1")
    return "ok" if [item.get("id") for item in result] == ["cedar-electronics-01-1"] else "wrong_offer"


def run(port, duration, report, model):
    interval = 12
    started = datetime.now(timezone.utc).isoformat()
    samples = defaultdict(list)
    targets = {"discovery": 8000, "private": 2000, "direct": 500}
    with ThreadPoolExecutor(max_workers=20) as pool:
        clients = list(pool.map(lambda i: Client(port).login() if 6 <= i < 14 else Client(port), range(20)))

        def burst():
            barrier = threading.Barrier(20)
            def one(i):
                barrier.wait(timeout=10)
                before = time.perf_counter()
                try:
                    status = operation(clients[i], i)
                except (RuntimeError, OSError, ValueError, KeyError) as failure:
                    status = str(failure).split()[0] if isinstance(failure, RuntimeError) else type(failure).__name__
                group = "discovery" if i < 6 else "private" if i < 14 else "direct"
                return group, (round((time.perf_counter() - before) * 1000, 1), status)
            return list(pool.map(one, range(20)))

        first_result = defaultdict(list)
        for group, sample in burst():
            first_result[group].append(sample)
        # This first burst is reported separately, with no assumption about model residency.
        load_ms = warm_ollama(model) if model else None
        start = time.monotonic()
        batches = 0
        while time.monotonic() - start < duration:
            for group, sample in burst():
                samples[group].append(sample)
            batches += 1
            elapsed = time.monotonic() - start
            if batches == 1 or batches % 5 == 0:
                write_json(report, {"finished": False, "batches": batches, "elapsedSeconds": round(elapsed, 1),
                                    "phases": {key: summarize(values) for key, values in samples.items()}})
            time.sleep(max(0, min(batches * interval, duration) - elapsed))

    phases = {key: {**summarize(samples[key]), "targetMs": target} for key, target in targets.items()}
    total = summarize([item for values in samples.values() for item in values])
    success = total["valid"] / total["requests"]
    report_data = {"finished": True, "startedAt": started, "elapsedSeconds": round(time.monotonic() - start, 1),
                   "concurrency": 20, "batchIntervalSeconds": interval, "batches": batches,
                   "modelWarmup": {"model": model, "loadMs": load_ms},
                   "firstBurst": {key: summarize(values) for key, values in first_result.items()},
                   "phases": phases, "total": total, "successRate": success,
                   "gatePassed": success >= .99 and all(v["p95_success_ms"] is not None and
                       v["p95_success_ms"] <= v["targetMs"] for v in phases.values())}
    write_json(report, report_data)
    return int(not report_data["gatePassed"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=25173)
    parser.add_argument("--seconds", type=int, default=1800)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--warm-ollama", metavar="MODEL")
    args = parser.parse_args()
    if args.seconds < 1:
        parser.error("--seconds must be positive")
    raise SystemExit(run(args.port, args.seconds, args.report, args.warm_ollama))
