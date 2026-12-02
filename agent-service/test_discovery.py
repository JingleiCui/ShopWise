from langgraph.checkpoint.memory import InMemorySaver

import discovery
from intents import Intent
import config
import pytest


@pytest.mark.parametrize(("question", "expected"), [
    ("帮我找个保温杯", "insulated cup"),
    ("想买户外的瑜伽垫", "yoga mat"),
])
def test_product_name_does_not_create_an_extra_spec(monkeypatch, question, expected):
    monkeypatch.setattr(config, "MODE", "offline")
    calls = []

    def catalog(path, params):
        calls.append(params["q"])
        return {"sources": [{"provider": "local", "status": "empty", "offers": []}]}

    monkeypatch.setattr(discovery, "get", catalog)
    discovery.turn(discovery.graph_for(InMemorySaver()), "product-recall", question, shop_id="cedar")
    assert calls == [expected]


def test_china_budget_and_transient_catalog(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    calls = []
    card = {"provider": "shopify", "variantId": "fixture-only", "available": True,
            "url": "https://example.com/not-in-checkpoint"}
    def provider(path, params):
        calls.append(params)
        return {"sources": [{"provider": "shopify", "status": "ok", "offers": [card]}]}
    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    initial = discovery.turn(graph, "guest", "帮我找一盏能寄到杭州、到手不超过 300 元的阅读灯")
    followup = discovery.turn(graph, "guest", "把预算改成 500")
    assert initial["offers"] == [{**card, "deliveryEligibility": "unknown", "landedAmountMinor": None,
                                  "estimatedDeliveryDays": None}]
    assert initial["filters"]["landed"] is True
    assert followup["filters"]["city"] == "杭州"
    assert calls == [{"q": "desk lamp reading", "budget": 300}, {"q": "desk lamp reading", "budget": 500}]
    state = graph.get_state({"configurable": {"thread_id": "discovery/guest"}}).values
    assert card["url"] not in repr(state)
    assert "税费" in initial["text"]


def test_model_timeout_downgrades_without_forwarding_contact(monkeypatch):
    received = []

    def timeout(message, filters, metrics, *, timeout):
        received.append((message, filters))
        raise discovery.httpx.ReadTimeout("routing fixture")

    def provider(path, params):
        assert params == {"q": "desk lamp"}
        return {"sources": [{"provider": "shopify", "status": "empty", "offers": []}]}

    monkeypatch.setattr(discovery, "choose", timeout)
    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    result = discovery.turn(graph, "guest", "帮我找台灯，手机号：13800000000，test@example.invalid")
    assert len(received) == 1
    assert "台灯" in received[0][0]
    assert "13800000000" not in received[0][0] and "@" not in received[0][0]
    assert result["routing"] == "offline"
    assert result["status"] == "degraded"
    assert result["degradation"] == "model_timeout"
    assert result["sources"] == {"shopify": "empty"}


def test_batched_comparison_preserves_displayed_order_across_turns(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    cards = [{"provider": "shopify", "variantId": str(i), "available": True} for i in range(1, 5)]
    calls = []

    def provider(path, params):
        if not path:
            return {"sources": [{"provider": "shopify", "status": "ok", "offers": cards}]}
        calls.append((path, params["id"]))
        return {"offers": [card for card in cards if card["variantId"] in params["id"]]}

    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    discovery.turn(graph, "guest", "找能寄到杭州的台灯，预算300元")
    result = discovery.turn(graph, "guest", "比较第4和第2款")
    assert result["comparison"]
    assert [offer["variantId"] for offer in result["offers"]] == ["4", "2"]
    assert result["filters"]["budget"] == 300
    discovery.turn(graph, "guest", "比较第1和第2款")
    assert calls == [("/shopify/compare", ["4", "2"]), ("/shopify/compare", ["4", "2"])]


def test_switch_to_unknown_product_does_not_reuse_old_search(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    calls = []

    def provider(path, params):
        calls.append(params)
        return {"sources": [{"provider": "shopify", "status": "empty", "offers": []}]}

    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    discovery.turn(graph, "guest", "预算300元，给我找一盏阅读灯")
    clarification = discovery.turn(graph, "guest", "改看咖啡磨豆机")
    assert "商品的英文名或型号" in clarification["text"]
    assert calls == [{"q": "desk lamp reading", "budget": 300}]
    assert "keyword" not in clarification["filters"]
    assert "use" not in clarification["filters"]
    discovery.turn(graph, "guest", "coffee grinder")
    assert calls[-1] == {"q": "coffee grinder", "budget": 300}


def test_selected_offer_evidence_is_scoped_and_keeps_discovery_state(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    lamps = [
        {"provider": "shopify", "variantId": "one", "title": "有调光规格", "attributes": {"调光": "三级"}},
        {"provider": "shopify", "variantId": "two", "title": "无调光资料"},
    ]

    def provider(path, params):
        if not path:
            return {"sources": [{"provider": "shopify", "status": "ok", "offers": lamps}]}
        assert path == "/shopify/compare" and params == {"id": ["two", "one"]}
        return {"offers": lamps + [{"provider": "shopify", "variantId": "other"}]}

    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    first = discovery.turn(graph, "new-guest", "哪款支持调光？",
                           references=[("shopify", "two"), ("shopify", "one")])
    assert first["filters"] == {}
    assert len(first["offers"]) == 2
    ctx = {"configurable": {"thread_id": "discovery/new-guest"}}
    assert "有调光规格" not in repr(graph.get_state(ctx).values)
    discovery.turn(graph, "guest", "寄到杭州的阅读灯，预算300元")
    result = discovery.turn(graph, "guest", "哪款支持调光？",
                            references=[("shopify", "two"), ("shopify", "one")])
    assert [offer["variantId"] for offer in result["offers"]] == ["two", "one"]
    assert "调光 三级" in result["text"]
    assert "商家未提供可核实的调光规格" in result["text"]
    followup = discovery.turn(graph, "guest", "把预算改成 500")
    assert followup["filters"]["city"] == "杭州"
    assert followup["filters"]["budget"] == 500
def test_retry_does_not_infer_an_in_stock_requirement(monkeypatch):
    def choose(message, filters, metrics, *, timeout):
        metrics["mode"] = "live"
        return Intent(action="search", inStock=True)

    offer = {"provider": "shopify", "variantId": "fixture-out-of-stock", "available": False}
    def catalog(path, params):
        return {"sources": [
            {"provider": "shopify", "status": "ok", "offers": [offer]},
            {"provider": "ebay", "status": "timeout", "offers": []},
        ]}

    monkeypatch.setattr(discovery, "choose", choose)
    monkeypatch.setattr(discovery, "get", catalog)
    graph = discovery.graph_for(InMemorySaver())
    first = discovery.turn(graph, "guest", "找耳机")
    assert first["offers"] == [offer]
    retry = discovery.turn(graph, "guest", "再找一次")
    assert retry["degradation"] == "source_partial"
    assert retry["offers"] == [offer]
    filtered = discovery.turn(graph, "guest", "只看现货")
    assert filtered["offers"] == []
def test_local_delivery_requires_known_city_and_respects_total_budget():
    offer = {"amountMinor": 4500, "delivery": {"shippingMinor": 500, "remoteShippingMinor": 2400, "deliveryDays": 2}}
    limits = {"landed": True, "budget": 50, "maxDeliveryDays": 2}
    assert discovery.delivery_evidence(offer, limits)["deliveryEligibility"] == "unknown"
    assert discovery.delivery_evidence(offer, {**limits, "city": "杭州"})["landedAmountMinor"] == 5000
    assert discovery.delivery_evidence(offer, {**limits, "city": "拉萨"}) is None
    assert discovery.delivery_evidence(offer, {**limits, "city": "杭州", "maxDeliveryDays": 1}) is None
