"""Parse explicit shopping constraints and verify them against catalog facts."""
import re
import unicodedata
from decimal import Decimal

COLORS = {
    "白色": ("white",), "黑色": ("black",), "蓝色": ("blue", "navy"),
    "红色": ("red",), "灰色": ("grey", "gray"), "绿色": ("green",),
    "粉色": ("pink",), "黄色": ("yellow",), "紫色": ("purple",),
}
FEATURES = {
    "无线": ("connectivity", "wireless|bluetooth|无线|蓝牙", "wired|有线"),
    "有线": ("connectivity", "wired|有线", "wireless|bluetooth|无线|蓝牙"),
    "可调光": ("dimming", "yes|true|dimmable|可调光|无极调光|级|level", "no|false|non.dimmable|不支持|不可"),
    "防水": ("water resistance", "yes|true|waterproof|防水|ipx[4-9]", "no|false|不支持|不防水"),
    "降噪": ("noise cancellation", "yes|true|anc|降噪", "no|false|不支持|无降噪"),
    "纯棉": ("material", "100% cotton|纯棉|全棉", "polyester|涤纶"),
    "保温": ("insulation", "yes|true|insulated|保温", "no|false|不保温"),
}
ATTRIBUTE_KEYS = {"颜色": "color", "colour": "color", "连接方式": "connectivity",
                  "材质": "material", "调光": "dimming", "是否可调光": "dimming",
                  "防水": "water resistance", "降噪": "noise cancellation", "保温": "insulation"}
NEGATIVE = ("不想要", "不需要", "不要", "排除", "拒绝", "不能是", "不选", "不用")
POLARITY = re.compile("|".join(NEGATIVE + ("只要", "只看", "必须", "改成", "换成", "需要", "想要", "要")))
DIGITS = {digit: n for n, digit in enumerate("零一二三四五六七八九")}
DIGITS.update({"〇": 0, "两": 2})
MONEY = r"(?:[0-9]+(?:\.[0-9]+)?|[零〇一二两三四五六七八九十百千万]+(?:点[零〇一二三四五六七八九]+)?)"
BUDGET = re.compile(rf"(?:预算(?:改(?:到|为|成)|是|在)?|不超过|最多|上限|控制在|降到|提高到|改成|改为|改到)\s*[:：]?\s*[¥￥]?\s*({MONEY})(?![a-zA-Z0-9])|({MONEY})\s*(?:元|块|人民币|以内|以下)")

def amount(text):
    if text[0].isdigit():
        return float(text)
    integer, _, fraction = text.partition("点")
    if all(char in DIGITS for char in integer):
        whole = int("".join(str(DIGITS[char]) for char in integer))
    else:
        whole = group = digit = 0
        for char in integer:
            if char in DIGITS:
                digit = DIGITS[char]
            elif char == "万":
                whole += (group + digit or 1) * 10000
                digit = group = 0
            else:
                group += (digit or 1) * {"十": 10, "百": 100, "千": 1000}[char]
                digit = 0
        whole += group + digit
    return float(str(whole) + ("." + "".join(str(DIGITS[c]) for c in fraction) if fraction else ""))


def update(filters, message):
    text = unicodedata.normalize("NFKC", message)
    budget = next((match for match in BUDGET.finditer(text)
                   if not text[match.end():].lstrip().startswith("天")), None)
    if budget:
        filters["budget"] = min(amount(budget[1] or budget[2]), 1e8)
    if re.search("预算不限|不限预算", text):
        filters.pop("budget", None)
    if re.search("到手|含运费|含税|把运费算|连运费", text):
        filters["landed"] = True
    if re.search("只算商品价|仅看?商品价|不含运费|商品价不超过", text):
        filters.pop("landed", None)
    city = re.search(r"(?:寄到|送到|收货地[为是]?|配送至)\s*([\u4e00-\u9fff]{2,8}?)(?:市|[，,。、\s]|的|$)", text)
    if city:
        filters["city"] = city[1]
    if days := re.search(r"([1-9][0-9]?)\s*天内", text):
        filters["maxDeliveryDays"] = int(days[1])
        filters.pop("deadlineUnresolved", None)
    elif "不急" in text or "不限到货" in text:
        filters.pop("maxDeliveryDays", None)
        filters.pop("deadlineUnresolved", None)
    elif re.search(r"周[一二三四五六日天]前|\d{1,2}月\d{1,2}日前|明天前", text):
        filters.pop("maxDeliveryDays", None)
        filters["deadlineUnresolved"] = True
    if re.search("包括缺货|不限库存", text):
        filters["inStock"] = False
    elif re.search("只看.{0,3}(?:现货|有货|有库存)|必须有货|要现货|有货的", text):
        filters["inStock"] = True
    for names, field, reset in ((COLORS, "Colors", "不限颜色|颜色不限"),
                                (FEATURES, "Specs", "不限规格|规格不限")):
        if re.search(reset, text):
            filters.pop("required" + field, None)
            filters.pop("excluded" + field, None)
        decisions = {}
        choices = re.compile("|".join(names))
        for clause in re.split(r"[，。；,;！!？?]|但是|但", text):
            if field == "Specs":
                clause = clause.replace("保温杯", "水杯")
            for match in choices.finditer(clause):
                label = match[0]
                prefix, suffix = clause[:match.start()], clause[match.end():]
                polarity = POLARITY.findall(prefix)
                if re.match(r"不考虑|不要|不选|除外", suffix):
                    decisions[label] = False
                elif polarity:
                    decisions[label] = polarity[-1] not in NEGATIVE
                elif not re.search("吗|是否|哪款|哪个|对比|比较|支持|有没有|有无|已经有|我家有|买过", clause):
                    if field == "Colors" or label in {"无线", "有线", "可调光", "纯棉", "防水", "降噪"}:
                        decisions[label] = True
        positive = [label for label, required in decisions.items() if required]
        negative = [label for label, required in decisions.items() if not required]
        if positive:
            filters["required" + field] = positive
        if negative:
            filters["excluded" + field] = list(dict.fromkeys(filters.get("excluded" + field, []) + negative))
        for key, removed in (("required" + field, negative), ("excluded" + field, positive)):
            if key in filters and removed:
                kept = [label for label in filters[key] if label not in removed]
                if kept:
                    filters[key] = kept
                else:
                    filters.pop(key)


def verify(offer, filters):
    checks = []

    def evidence(key, label, result, source, value=None):
        check = {"key": key, "label": label, "status": result, "source": source}
        if value is not None:
            check["evidence"] = str(value)
        checks.append(check)

    checked = dict(offer)
    budget = filters.get("budget")
    if budget is not None:
        item_currency = offer.get("currency") == "CNY"
        price = offer.get("price") if item_currency else (offer.get("referenceCny") or {}).get("amount")
        landed = filters.get("landed", False)
        landed_minor = offer.get("landedAmountMinor") if landed else None
        known_price = Decimal(landed_minor) / 100 if landed_minor is not None else price
        difference = None if known_price is None else Decimal(str(known_price)) - Decimal(str(budget))
        if difference is not None and difference > 0:
            checked["budgetCheck"] = {"status": "over", "overBy": float(difference)}
            result = "unmet"
        elif difference is None or (landed and landed_minor is None):
            checked["budgetCheck"] = {"status": "unknown"}
            result = "unknown"
        else:
            checked["budgetCheck"] = {"status": "within"}
            result = "met"
        source = "landed_cost" if landed else ("item_price" if item_currency else "reference_cny")
        value = (f"估算到手价 ¥{known_price:.2f}" if landed_minor is not None else
                 (None if price is None else f"商品价参考 ¥{price}"))
        evidence("budget", "到手价预算" if landed else "商品价预算", result, source, value)
    if (deadline := filters.get("maxDeliveryDays")) is not None:
        days = offer.get("estimatedDeliveryDays")
        result = "unknown" if days is None else ("met" if days <= deadline else "unmet")
        evidence("deliveryDeadline", "到货时限", result, "delivery_estimate",
                 None if days is None else f"预计 {days} 天")
    elif filters.get("deadlineUnresolved"):
        evidence("deliveryDeadline", "到货时限", "unknown", "delivery_estimate")
    if filters.get("inStock") is True:
        available = offer.get("available")
        evidence("stock", "现货", {True:"met", False:"unmet", None:"unknown"}[available], "availability")
    attrs = {ATTRIBUTE_KEYS.get(key.lower(), key.lower()): str(value) for key, value in (offer.get("attributes") or {}).items()}
    color = attrs.get("color", "").strip().lower()
    actual_color = next((label for label, aliases in COLORS.items() if color in (label, *aliases)), None)
    for key, label, required in (("requiredColors", "所需颜色", True), ("excludedColors", "排除颜色", False)):
        if key in filters:
            status = "unknown" if actual_color is None else ("met" if (actual_color in filters[key]) == required else "unmet")
            evidence(key, label, status, "merchant_attribute", actual_color)
    for field, required in (("required", True), ("excluded", False)):
        for label in filters.get(field + "Specs", []):
            if label not in FEATURES:
                continue
            attribute, yes, no = FEATURES[label]
            value = attrs.get(attribute)
            actual = None
            if value and re.search(no, value, re.I):
                actual = False
            elif value and re.search(yes, value, re.I):
                actual = True
            status = "unknown" if actual is None else ("met" if actual == required else "unmet")
            evidence(field + "Spec:" + label, label if required else "排除" + label, status, "merchant_attribute", value)
    if not checks:
        return offer
    states = {check["status"] for check in checks}
    status = "unmet" if "unmet" in states else ("unknown" if "unknown" in states else "met")
    return {**checked, "constraintChecks": checks, "constraintStatus": status, "meetsFilters": status == "met"}
