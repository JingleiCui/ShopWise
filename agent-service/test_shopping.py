from langgraph.checkpoint.memory import InMemorySaver

import config
from adapters import runtime
from evaluate import Demo
from main import Turn, graph_for, process


def test_brand_exclusion_keeps_category_through_account_and_compare(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    token = runtime.set(Demo())
    graph = graph_for(InMemorySaver())

    def turn(index, message):
        return process(graph, Turn(threadId="buyer", requestId=str(index), message=message))

    try:
        initial = turn(1, "帮我找耳机")
        assert any(row["title"].startswith("Apple ") for row in initial["products"])
        turn(2, "我的账户信息")
        filtered = turn(3, "排除品牌 Apple")
        assert filtered["products"]
        assert all(row["kind"] == "耳机" and not row["sourceTitle"].startswith("Apple ") for row in filtered["products"])
        compared = turn(4, "比较前两款")
        assert not compared["products"]
        assert "请先选出两款" in compared["text"]
        restored = turn(5, "品牌不限")
        assert restored["products"] == initial["products"]
    finally:
        runtime.reset(token)
