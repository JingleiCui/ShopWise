from langgraph.checkpoint.memory import InMemorySaver
import pytest

import discovery
from intents import Intent
import config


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


def test_repriced_comparison_reports_current_budget_and_stock(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    cards = [
        {"provider": "shopify", "variantId": "raised", "currency": "CNY", "price": 220, "available": True},
        {"provider": "shopify", "variantId": "unknown", "currency": "USD", "price": 25, "available": True},
        {"provider": "shopify", "variantId": "sold", "currency": "USD", "price": 35,
         "referenceCny": {"amount": 250}, "available": True},
        {"provider": "shopify", "variantId": "limit", "currency": "USD", "price": 40,
         "referenceCny": {"amount": 300}, "available": True},
    ]
    updated = [dict(cards[0], price=420), cards[1], dict(cards[2], available=False), cards[3]]

    def provider(path, params):
        if not path:
            return {"sources": [{"provider": "shopify", "status": "ok", "offers": cards}]}
        return {"offers": updated}

    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    discovery.turn(graph, "guest", "找寄到杭州的台灯，预算300元，只看现货")
    result = discovery.turn(graph, "guest", "比较第3、第1、第2和第4款")
    assert result["filters"]["city"] == "杭州"
    assert [offer["variantId"] for offer in result["offers"]] == ["limit", "raised", "sold", "unknown"]
    assert [offer["budgetCheck"] for offer in result["offers"]] == [
        {"status": "within"}, {"status": "over", "overBy": 120},
        {"status": "within"}, {"status": "unknown"},
    ]
    assert [offer["meetsFilters"] for offer in result["offers"]] == [True, False, False, False]
    assert "1 款符合当前筛选条件" in result["text"]
    selected = discovery.turn(graph, "guest", "核对商品价格", references=[("shopify", "raised")])
    assert selected["offers"][0]["budgetCheck"] == {"status": "over", "overBy": 120}
    scoped = discovery.turn(graph, "selected", "只看现货，不超过300元",
                            references=[("shopify", "sold"), ("shopify", "limit")])
    assert scoped["filters"] == {"budget": 300, "inStock": True}
    assert [offer["meetsFilters"] for offer in scoped["offers"]] == [False, True]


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
    result_card, = initial["offers"]
    assert all(result_card[key] == value for key, value in card.items())
    assert result_card["budgetCheck"] == {"status": "unknown"}
    assert result_card["deliveryEligibility"] == "unknown"
    assert result_card["landedAmountMinor"] is None
    assert result_card["estimatedDeliveryDays"] is None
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


@pytest.mark.parametrize(("message", "budget"), [
    ("找耳机，三百元", 300), ("找预算两千零五元的耳机", 2005),
    ("一千二百五十块以内的耳机", 1250), ("找耳机，预算改到三百五十点五元", 350.5),
    ("不超过￥３００．５０的耳机", 300.5), ("找 300mAh 的耳机", None),
])
def test_explicit_chinese_budget_is_distinct_from_product_spec(monkeypatch, message, budget):
    monkeypatch.setattr(config, "MODE", "offline")
    monkeypatch.setattr(discovery, "get", lambda path, params: {"sources": []})
    result = discovery.turn(discovery.graph_for(InMemorySaver()), "guest", message)
    assert result["filters"].get("budget") == budget


def test_search_excludes_wrong_variants_and_reports_missing_evidence(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    base = {"provider": "shopify", "price": 199, "currency": "CNY", "available": True}
    offers = [
        dict(base, variantId="unknown", title="无线蓝色耳机"),
        dict(base, variantId="white", attributes={"color": "white", "connectivity": "wireless"}),
        dict(base, variantId="wired", attributes={"color": "black", "connectivity": "wired"}),
        dict(base, variantId="good", attributes={"colour": "蓝色", "connectivity": "Bluetooth"}),
    ]

    def provider(path, params):
        assert params == {"q": "headphones", "budget": 300}
        return {"sources": [{"provider": "shopify", "status": "ok", "offers": offers}],
                "matches": [{"evidence": "GTIN", "offers": ["shopify/good", "shopify/white"]}]}

    monkeypatch.setattr(discovery, "get", provider)
    result = discovery.turn(discovery.graph_for(InMemorySaver()), "guest", "找耳机，预算三百元，只要无线，不要白色，只看现货")
    assert [offer["variantId"] for offer in result["offers"]] == ["good", "unknown"]
    assert [offer["constraintStatus"] for offer in result["offers"]] == ["met", "unknown"]
    assert [offer["meetsFilters"] for offer in result["offers"]] == [True, False]
    assert result["matches"] == []
    good, uncertain = result["offers"]
    assert {check["key"]: check["status"] for check in good["constraintChecks"]} == {
        "budget": "met", "stock": "met", "excludedColors": "met", "requiredSpec:无线": "met",
    }
    assert next(check for check in good["constraintChecks"] if check["key"] == "excludedColors")["evidence"] == "蓝色"
    assert next(check for check in uncertain["constraintChecks"] if check["key"] == "requiredSpec:无线")["status"] == "unknown"


def test_landed_budget_stays_unknown_and_can_be_switched_to_item_price(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    offer = {"provider": "shopify", "variantId": "one", "price": 200, "currency": "CNY"}

    def provider(path, params):
        return {"offers": [offer]} if path else {"sources": [{"provider": "shopify", "status": "ok", "offers": [offer]}]}

    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    first = discovery.turn(graph, "guest", "帮我找台灯，含运费和税费到手不超过三百元")
    second = discovery.turn(graph, "guest", "再找一次")
    selected = discovery.turn(graph, "guest", "核对商品价格", references=[("shopify", "one")])
    for result in (first, second, selected):
        card = result["offers"][0]
        assert result["filters"]["landed"] is True
        assert card["budgetCheck"] == {"status": "unknown"}
        assert card["constraintChecks"][0]["source"] == "landed_cost"
        assert card["meetsFilters"] is False
        assert "运费" in result["text"]
    item = discovery.turn(graph, "guest", "预算只算商品价")
    assert item["offers"][0]["budgetCheck"] == {"status": "within"}
    assert item["offers"][0]["constraintChecks"][0]["source"] == "item_price"


def test_constraints_survive_timeout_and_recheck_changed_comparison_variants(monkeypatch):
    def time_out(message, filters, metrics, *, timeout):
        raise discovery.httpx.ReadTimeout("routing fixture")

    common = {"provider": "shopify", "price": 100, "currency": "CNY", "available": True}
    initial = [dict(common, variantId="one", attributes={"color": "blue", "dimming": "3 levels"}),
               dict(common, variantId="two", attributes={"color": "black", "dimming": "yes"})]
    repriced = [dict(initial[0], attributes={"color": "blue", "dimming": "no"}),
                dict(initial[1], attributes={"color": "black"})]

    def provider(path, params):
        return {"offers": repriced} if path else {"sources": [{"provider": "shopify", "status": "ok", "offers": initial}]}

    monkeypatch.setattr(discovery, "get", provider)
    monkeypatch.setattr(discovery, "choose", time_out)
    graph = discovery.graph_for(InMemorySaver())
    first = discovery.turn(graph, "guest", "找台灯，只要可调光，不要白色和红色，预算三百元")
    assert first["filters"]["excludedColors"] == ["白色", "红色"]
    result = discovery.turn(graph, "guest", "对比第1款和第2款，预算改为两百元")
    assert result["degradation"] == "model_timeout"
    assert result["filters"]["budget"] == 200
    assert result["filters"]["requiredSpecs"] == ["可调光"]
    assert [offer["constraintStatus"] for offer in result["offers"]] == ["unmet", "unknown"]
    assert "0 款符合当前筛选条件" in result["text"]
    selected = discovery.turn(graph, "guest", "只要黑色，不限规格", references=[("shopify", "two")])
    assert selected["filters"]["requiredColors"] == ["黑色"]
    assert "requiredSpecs" not in selected["filters"]
    assert selected["offers"][0]["constraintStatus"] == "met"


def test_hard_constraints_are_not_inferred_from_model_or_selected_question(monkeypatch):
    def choose(message, filters, metrics, *, timeout):
        return Intent(action="search", budget=999, spec="白色", inStock=True)

    card = {"provider": "shopify", "variantId": "one", "available": False}

    def provider(path, params):
        return {"offers": [card]} if path else {"sources": [{"provider": "shopify", "status": "ok", "offers": [card]}]}

    monkeypatch.setattr(discovery, "get", provider)
    monkeypatch.setattr(discovery, "choose", choose)
    graph = discovery.graph_for(InMemorySaver())
    search = discovery.turn(graph, "guest", "找耳机")
    assert search["offers"] == [card]
    selected = discovery.turn(graph, "guest", "这款有货吗，支持无线吗？", references=[("shopify", "one")])
    assert "inStock" not in selected["filters"] and "requiredSpecs" not in selected["filters"]
    assert selected["offers"] == [card]


def test_zh_budget_and_exclusion_survive_model_timeout(monkeypatch):
    def timeout(*args, **kwargs):
        raise discovery.httpx.ReadTimeout("routing fixture")

    lamps = [
        {"provider": "shopify", "variantId": "white", "currency": "CNY", "price": 200,
         "attributes": {"color": "White"}},
        {"provider": "shopify", "variantId": "blue", "currency": "CNY", "price": 300,
         "attributes": {"颜色": "蓝色"}},
        {"provider": "shopify", "variantId": "unknown", "currency": "CNY", "price": 220},
    ]
    calls = []

    def provider(path, params):
        calls.append(params)
        return {"sources": [{"provider": "shopify", "status": "ok", "offers": lamps}]}

    monkeypatch.setattr(discovery, "choose", timeout)
    monkeypatch.setattr(discovery, "get", provider)
    graph = discovery.graph_for(InMemorySaver())
    discovery.turn(graph, "guest", "寄到杭州的阅读灯，预算三百元")
    result = discovery.turn(graph, "guest", "不要白色，预算不变")
    assert calls[-1] == {"q": "desk lamp reading", "budget": 300}
    assert result["filters"]["excludedColors"] == ["白色"]
    assert [(offer["variantId"], offer["constraintStatus"]) for offer in result["offers"]] == [
        ("blue", "met"), ("unknown", "unknown"),
    ]
    landed = discovery.turn(graph, "guest", "到手价不超过300元")
    assert all(offer["budgetCheck"]["status"] == "unknown" for offer in landed["offers"])


def test_comparison_and_pre_sale_policy_use_selected_merchant_facts(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    offers = [
        {"provider": "shopify", "variantId": "a", "title": "阅读灯 A",
         "merchantShop": "a.myshopify.com", "returnPolicy": "签收后 7 天内可申请。",
         "attributes": {"调光": "三级"}},
        {"provider": "shopify", "variantId": "b", "title": "阅读灯 B"},
    ]
    monkeypatch.setattr(discovery, "get", lambda path, params:
        {"offers": offers} if path else {"sources": [{"provider": "shopify", "status": "ok", "offers": offers}]})
    graph = discovery.graph_for(InMemorySaver())
    discovery.turn(graph, "policy", "看看阅读灯")
    comparison = discovery.turn(graph, "policy", "比较第1和第2款，哪款支持调光？")
    assert "阅读灯 A：调光 三级" in comparison["text"]
    policy = discovery.turn(graph, "policy", "这两款能退吗？", references=[("shopify", "a"), ("shopify", "b")])
    assert "a.myshopify.com 签收后 7 天内可申请。" in policy["text"]
    assert "阅读灯 B：商家未提供可核实的退货条款" in policy["text"]


def test_local_delivery_requires_known_city_and_respects_total_budget():
    offer = {"amountMinor": 4500, "delivery": {"shippingMinor": 500, "remoteShippingMinor": 2400, "deliveryDays": 2}}
    limits = {"landed": True, "budget": 50, "maxDeliveryDays": 2}
    assert discovery.delivery_evidence(offer, limits)["deliveryEligibility"] == "unknown"
    assert discovery.delivery_evidence(offer, {**limits, "city": "杭州"})["landedAmountMinor"] == 5000
    assert discovery.delivery_evidence(offer, {**limits, "city": "拉萨"}) is None
    assert discovery.delivery_evidence(offer, {**limits, "city": "杭州", "maxDeliveryDays": 1}) is None


def test_local_search_and_reprice_share_delivery_and_budget_evidence(monkeypatch):
    monkeypatch.setattr(config, "MODE", "offline")
    base = {"provider": "local", "shopId": "cedar", "currency": "CNY", "price": 45, "amountMinor": 4500,
            "delivery": {"shippingMinor": 500, "remoteShippingMinor": 2400, "deliveryDays": 2}}
    cards = [dict(base, variantId="cedar-one"), dict(base, variantId="cedar-two")]
    repriced = dict(cards[0], delivery={**base["delivery"], "shippingMinor": 600})
    other_shop = dict(cards[1], variantId="harbor-two", shopId="harbor")

    def catalog(path, params):
        if not path:
            assert params["shopId"] == "cedar"
            return {"sources": [{"provider": "local", "status": "ok", "offers": [*cards, other_shop]}]}
        return {"offers": [repriced, cards[1], other_shop]}

    monkeypatch.setattr(discovery, "get", catalog)
    graph = discovery.graph_for(InMemorySaver())
    result = discovery.turn(graph, "guest", "找能送到杭州、到手不超过五十元、2天内送达的阅读灯", shop_id="cedar")
    assert [offer["variantId"] for offer in result["offers"]] == ["cedar-one", "cedar-two"]
    assert result["offers"][0]["landedAmountMinor"] == 5000
    assert result["offers"][0]["estimatedDeliveryDays"] == 2
    assert result["offers"][0]["budgetCheck"] == {"status": "within"}
    assert result["offers"][0]["meetsFilters"] is True

    comparison = discovery.turn(graph, "guest", "比较第1款和第2款", shop_id="cedar")
    assert [offer["variantId"] for offer in comparison["offers"]] == ["cedar-one", "cedar-two"]
    assert comparison["offers"][0]["deliveryEligibility"] == "unmet"
    assert comparison["offers"][0]["budgetCheck"] == {"status": "over", "overBy": 1}
    assert comparison["offers"][0]["meetsFilters"] is False
    assert comparison["offers"][1]["meetsFilters"] is True

    inspected = discovery.turn(graph, "guest", "改成1天内送达", shop_id="cedar",
                               references=[("local", "cedar-two")])
    assert inspected["filters"]["maxDeliveryDays"] == 1
    assert inspected["filters"]["budget"] == 50
    assert inspected["offers"][0]["deliveryEligibility"] == "unmet"
    assert inspected["offers"][0]["meetsFilters"] is False
