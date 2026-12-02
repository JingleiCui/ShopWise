"""Check a configured live model against the running ShopWise local catalog."""

import argparse
import json
from pathlib import Path
from time import perf_counter

import httpx
from langgraph.checkpoint.memory import InMemorySaver

import config
import discovery


def run():
    graph = discovery.graph_for(InMemorySaver())
    checks = (
        ("cross-shop", "帮我找能寄到杭州、到手不超过300元的耳机", "", ["cedar", "field", "harbor"]),
        ("shop-scope", "帮我找300元以内的耳机", "cedar", ["cedar"]),
    )
    results = []
    for name, message, shop, expected in checks:
        started = perf_counter()
        turn = discovery.turn(graph, name, message, shop_id=shop)
        actual = sorted({offer["shopId"] for offer in turn["offers"] if offer["provider"] == "local"})
        results.append({
            "check": name, "passed": (turn["routing"] == "live" and turn["status"] == "ok"
                                      and actual == expected and turn["filters"].get("keyword") == "headphones"),
            "routing": turn["routing"], "status": turn["status"], "degradation": turn["degradation"],
            "shops": actual, "tokens": turn["tokens"], "latencyMs": round((perf_counter() - started) * 1000),
        })
    return {"model": config.MODEL, "kind": "live-local-catalog-smoke", "checks": results}


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--report", type=Path)
    cli.add_argument("--warm-ollama", action="store_true", help="Warm the configured Ollama model before measuring")
    options = cli.parse_args()
    if not config.API_KEY:
        cli.error("configure the live model before running this check")
    config.MODE = "live"
    if options.warm_ollama:
        if config.MODEL_TRANSPORT != "ollama":
            cli.error("--warm-ollama requires QWEN_TRANSPORT=ollama")
        endpoint = config.MODEL_URL.rstrip("/").removesuffix("/v1") + "/api/generate"
        response = httpx.post(endpoint, json={"model": config.MODEL, "prompt": "OK", "stream": False,
            "think": False, "options": {"num_predict": 1}}, timeout=55, trust_env=False)
        response.raise_for_status()
    report = run()
    output = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if options.report:
        options.report.parent.mkdir(parents=True, exist_ok=True)
        options.report.write_text(output, encoding="utf-8")
    print(output, end="")
    raise SystemExit(not all(check["passed"] for check in report["checks"]))
