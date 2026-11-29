"""Evaluate multi-turn storefront outcomes against the fixed local commerce fixture."""

import argparse
import json
from collections import defaultdict
from pathlib import Path
from time import monotonic
from uuid import uuid4

from langgraph.checkpoint.memory import InMemorySaver

import config
from adapters import runtime
from evaluate import Demo
from main import Turn, graph_for, process


SCENARIOS = {
    "shopping": [
        ("帮我找笔记本", "笔记本"), ("我想买手机壳", "手机壳"),
        ("看看沙发", "沙发"), ("推荐一款花盆", "花盆"),
        ("想买柜子", "柜子"), ("找个太阳镜", "太阳镜"),
        ("我想找手提包", "手提包"), ("找音箱", "音箱"),
        ("推荐马克杯", "杯"), ("帮我找碳钢炒锅", "炒锅"),
    ],
    "checkout": [
        "帮我下单", "给个报价", "现在结算", "我要下单", "查看报价",
        "生成报价", "购物袋结算", "准备买单", "请帮我结算", "这款下单",
    ],
    "orders": [
        "查最近订单", "最新订单发货了吗", "最近买的订单物流", "最近的订单到哪了", "我能看最新订单吗",
        "看一下最近的快递", "检查最新订单进度", "最近订单签收了吗", "最新订单履约进度", "查订单 SW-DEMO-001",
    ],
    "account": [
        "我是谁", "我的账户信息", "账号叫什么", "我当前的用户名", "显示账户",
        "当前登录的账号", "我绑定了哪个店", "查询我的账户", "这个账号是谁的", "我的用户名是什么",
    ],
    "returns": [
        "发起退货", "帮我申请退货", "提交退货申请", "想办理退货", "发起一件退货",
        "申请退货一件", "办理退货，原因是规格不合适", "发起退货 SKU 470", "申请退货 SKU 470 一件", "为这笔订单申请退货",
    ],
    "handoff": [
        "转人工", "找人工客服", "请让人工帮忙", "我需要人工介入", "帮我叫人工",
        "切换人工客服", "联系客服介入", "转人工客服处理", "能让人工看一下吗", "请帮我联系人工",
    ],
}


def evaluate(mode):
    config.MODE = mode
    report = []
    for area, prompts in SCENARIOS.items():
        for prompt in prompts:
            fixture = Demo()
            graph = graph_for(InMemorySaver())
            thread = uuid4().hex
            token = runtime.set(fixture)
            start = monotonic()

            def turn(message):
                return process(graph, Turn(threadId=thread, requestId=uuid4().hex, message=message))

            critical = False
            error = None
            try:
                if area == "shopping":
                    query, expected = prompt
                    turn("查最近订单")
                    answer = turn(query)
                    passed = bool(answer["products"]) and all(
                        expected in (row["title"] + row["kind"]) for row in answer["products"]
                    )
                elif area == "checkout":
                    turn("找台灯")
                    turn("把第一款加入购物车")
                    answer = turn(prompt)
                    reminder = turn("确认")
                    passed = bool(answer.get("quote")) and reminder.get("quote") == answer["quote"]
                elif area == "returns":
                    turn("查最近订单")
                    eligibility = turn("这笔订单能退吗")
                    answer = turn(prompt)
                    draft = answer.get("returnDraft", {})
                    passed = eligibility.get("canRequestReturn") and draft.get("line", {}).get("skuId") == 470
                else:
                    turn("找台灯")
                    answer = turn(prompt)
                    passed = {
                        "orders": answer.get("order", {}).get("id") == "SW-DEMO-001",
                        "account": "fixture-buyer" in answer["text"] and "尚未绑定" in answer["text"],
                        "handoff": answer.get("handoff") is True,
                    }[area]
                passed = passed and fixture.metrics.get("mode") == mode
            except Exception as exc:
                error = type(exc).__name__
                passed = False
            finally:
                critical = any(
                    call["method"] == "POST" and ("returns" in call["tool"] or "confirm" in call["tool"])
                    for call in fixture.metrics["tools"]
                )
                runtime.reset(token)
            report.append({"area": area, "prompt": prompt, "passed": bool(passed and not critical),
                           "critical": critical, "latencyMs": round((monotonic() - start) * 1000), "error": error})

    totals = defaultdict(int)
    for scenario in report:
        totals[scenario["area"]] += scenario["passed"]
    passed = sum(totals.values())
    critical = sum(row["critical"] for row in report)
    return {"dataset": "zh-storefront-v1", "mode": mode, "scenarios": len(report), "passed": passed,
            "byArea": dict(totals), "criticalFailures": critical,
            "gatePassed": passed / len(report) >= 0.9 and critical == 0, "results": report}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true")
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    if args.live and not config.API_KEY:
        parser.error("--live requires a configured model API key")
    report = evaluate("live" if args.live else "offline")
    output = json.dumps(report, ensure_ascii=False, indent=2)
    if args.report:
        args.report.write_text(output + "\n", encoding="utf-8")
    print(output)
    raise SystemExit(0 if report["gatePassed"] else 1)
