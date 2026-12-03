"""Create the ShopWise synthetic commerce fixture without network dependencies."""

import argparse
from datetime import datetime, timedelta
import hashlib
import json
from pathlib import Path
import random


DEFAULT_CLOCK = "2026-12-02T10:00:00+08:00"
PRODUCTS = (
    ("electronics", "数码", ("无线耳机", "充电器", "移动电源", "便携音箱", "键盘", "鼠标")),
    ("fashion", "服饰", ("通勤背包", "休闲裤", "轻便外套", "防晒帽", "运动袜", "帆布包")),
    ("home", "家居", ("阅读灯", "保温杯", "靠垫", "收纳盒", "浴巾", "桌面风扇")),
    ("outdoors", "运动户外", ("徒步水壶", "野餐垫", "瑜伽垫", "折叠椅", "骑行手套", "弹力带")),
    ("personal-care", "美妆个护", ("护手霜", "洗面奶", "梳子", "发带", "沐浴露", "化妆包")),
    ("office", "办公文具", ("笔记本", "中性笔", "文件夹", "桌垫", "订书机", "笔筒")),
)
EDITION = ("基础款", "轻便款", "加强款")
SHOPS = (
    {"id": "cedar", "name": "青杉百货", "transactional": True},
    {"id": "harbor", "name": "港湾精选", "transactional": True},
    {"id": "field", "name": "山野货架", "transactional": False},
)


def generate(version, seed, clock):
    randomizer = random.Random(seed)
    skus = []
    for code, category, names in PRODUCTS:
        for index, title in enumerate(names):
            for edition, label in enumerate(EDITION if index < 5 else EDITION[:2]):
                model = f"{code}-{index + 1:02}-{edition + 1}"
                base_price = randomizer.randint(3_000, 28_000)
                for shop_index, shop in enumerate(SHOPS):
                    skus.append({
                        "id": f"{shop['id']}-{model}", "shopId": shop["id"], "model": model,
                        "category": category, "title": title, "variant": label, "currency": "CNY",
                        "amountMinor": base_price + 1_000 * shop_index,
                        "stock": 0 if (model == "electronics-01-3" and shop_index == 2) else randomizer.randint(3, 35),
                        "shippingMinor": 800 + 400 * shop_index,
                        "remoteShippingMinor": 4_800 + 400 * shop_index,
                        "deliveryDays": 2 + shop_index, "checkedAt": clock.isoformat(),
                    })
    policies = []
    for shop in SHOPS[:2]:
        boundary = (clock - timedelta(days=1)).isoformat()
        policies.extend([
            {"id": f"{shop['id']}-returns-v1", "shopId": shop["id"], "returnDays": 15,
             "startsAt": (clock - timedelta(days=365)).isoformat(), "endsAt": boundary},
            {"id": f"{shop['id']}-returns-v2", "shopId": shop["id"], "returnDays": 7,
             "startsAt": boundary, "endsAt": None},
        ])
    by_id = {sku["id"]: sku for sku in skus}
    orders = []
    for shop, owner, number, status in (("cedar", "buyer", "1001", "PARTIALLY_SHIPPED"),
                                        ("harbor", "buyer", "1001", "COMPLETED"),
                                        ("harbor", "buyer2", "1002", "PAID")):
        sku = by_id[f"{shop}-electronics-01-1"]
        address = "杭州市"
        lines = [{"id": "line-1", "skuId": sku["id"], "title": sku["title"], "variant": sku["variant"],
                  "amountMinor": sku["amountMinor"], "quantity": 2, "policyId": f"{shop}-returns-v1"}]
        packages = []
        if status != "PAID":
            packages = [{"id": "parcel-1", "lineId": "line-1", "quantity": 1,
                         "status": "DELIVERED" if status == "COMPLETED" else "IN_TRANSIT",
                         "tracking": f"LOCAL-{shop.upper()}-{number}-1", "checkedAt": clock.isoformat()},
                        {"id": "parcel-2", "lineId": "line-1", "quantity": 1,
                         "status": "DELIVERED" if status == "COMPLETED" else "PENDING",
                         "tracking": f"LOCAL-{shop.upper()}-{number}-2" if status == "COMPLETED" else None,
                         "checkedAt": clock.isoformat()}]
        refunds = [{"id": "refund-1", "lineId": "line-1", "quantity": 1,
                    "amountMinor": sku["amountMinor"], "status": "REFUNDED"}] if status == "COMPLETED" else []
        orders.append({"id": f"{shop}-{number}", "shopId": shop, "buyer": owner, "number": number,
                       "status": status, "placedAt": (clock - timedelta(days=3)).isoformat(),
                       "currency": sku["currency"], "city": address, "shippingMinor": sku["shippingMinor"],
                       "totalMinor": 2 * sku["amountMinor"] + sku["shippingMinor"],
                       "lines": lines, "packages": packages, "refunds": refunds})
    first, second = by_id["cedar-electronics-01-1"], by_id["harbor-electronics-01-1"]
    return {
        "dataVersion": version, "seed": seed, "scenarioClock": clock.isoformat(),
        "source": "ShopWise synthetic fixtures", "license": "Repository-authored synthetic data",
        "shops": SHOPS, "skus": sorted(skus, key=lambda sku: sku["id"]), "policies": policies, "orders": orders,
        "scenarios": {
            "sameModel": {"skus": [first["id"], second["id"]], "amountsMinor": [first["amountMinor"], second["amountMinor"]]},
            "sameTitleDifferentModel": {"skus": [first["id"], "harbor-electronics-01-2"]},
            "remoteBudget": {"sku": first["id"], "budgetMinor": first["amountMinor"] + first["shippingMinor"],
                             "remoteTotalMinor": first["amountMinor"] + first["remoteShippingMinor"]},
            "duplicateOrderNumber": {"buyer": "buyer", "number": "1001", "orders": ["cedar-1001", "harbor-1001"]},
            "splitDelivery": {"order": "cedar-1001", "statuses": ["IN_TRANSIT", "PENDING"]},
            "historicalPolicy": {"order": "harbor-1001", "line": "line-1", "policy": "harbor-returns-v1"},
            "partialRefund": {"order": "harbor-1001", "line": "line-1", "receipt": "refund-1", "quantity": 1,
                              "amountMinor": second["amountMinor"]},
        },
    }


def validate(data):
    def index(rows):
        result = {row["id"]: row for row in rows}
        if len(result) != len(rows):
            raise ValueError("duplicate fixture ID")
        return result

    shops, skus, policies = map(index, (data["shops"], data["skus"], data["policies"]))
    index(data["orders"])
    if len(shops) != 3 or sum(shop["transactional"] for shop in shops.values()) != 2:
        raise ValueError("expected two transactional shops and one public shop")
    if sum(sku["stock"] > 0 for sku in skus.values()) < 300 or len({sku["category"] for sku in skus.values()}) != 6:
        raise ValueError("expected six categories and at least 300 in-stock SKUs")
    for sku in skus.values():
        if sku["shopId"] not in shops or sku["currency"] != "CNY" or sku["amountMinor"] <= 0 or sku["stock"] < 0:
            raise ValueError(f"invalid SKU {sku['id']}")
    for shop in shops:
        last_end = None
        own = sorted((p for p in policies.values() if p["shopId"] == shop), key=lambda p: p["startsAt"])
        for index_in_shop, policy in enumerate(own):
            start, end = policy["startsAt"], policy["endsAt"]
            if ((end and end <= start) or (index_in_shop and (last_end is None or last_end > start))):
                raise ValueError(f"invalid policy interval {policy['id']}")
            last_end = end
    for order in data["orders"]:
        shop = order["shopId"]
        if not shops[shop]["transactional"]:
            raise ValueError(f"order in public shop {shop}")
        lines = index(order["lines"])
        total = order["shippingMinor"]
        for line in lines.values():
            sku, policy = skus[line["skuId"]], policies[line["policyId"]]
            if (line["quantity"] <= 0 or sku["shopId"] != shop or policy["shopId"] != shop
                    or sku["currency"] != order["currency"] or not policy["startsAt"] <= order["placedAt"]
                    or (policy["endsAt"] and order["placedAt"] >= policy["endsAt"])):
                raise ValueError(f"invalid line in {order['id']}")
            total += line["amountMinor"] * line["quantity"]
        if total != order["totalMinor"]:
            raise ValueError(f"invalid order total in {order['id']}")
        for rows in (order["packages"], order["refunds"]):
            quantities = {line_id: 0 for line_id in lines}
            for row in index(rows).values():
                quantities[row["lineId"]] += row["quantity"]
                if row["quantity"] <= 0 or quantities[row["lineId"]] > lines[row["lineId"]]["quantity"]:
                    raise ValueError(f"invalid quantity in {order['id']}")
                if "amountMinor" in row and row["amountMinor"] != row["quantity"] * lines[row["lineId"]]["amountMinor"]:
                    raise ValueError(f"invalid refund in {order['id']}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", default="synthetic-v1")
    parser.add_argument("--seed", type=int, default=20261202)
    parser.add_argument("--clock", default=DEFAULT_CLOCK)
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args()
    clock = datetime.fromisoformat(options.clock)
    if clock.utcoffset() is None:
        parser.error("--clock requires a timezone offset")
    fixture = generate(options.version, options.seed, clock)
    validate(fixture)
    result = (json.dumps(fixture, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")
    options.output.write_bytes(result)
    print(f"{fixture['dataVersion']} shops={len(fixture['shops'])} skus={len(fixture['skus'])} "
          f"orders={len(fixture['orders'])} sha256={hashlib.sha256(result).hexdigest()}")
