import json
import re
from typing import Literal
from urllib.parse import urlsplit

import httpx
from langchain_openai import ChatOpenAI
from pydantic import BaseModel, ConfigDict, Field

import config

Action = Literal["search", "compare", "cart", "add", "quote", "orders", "account", "returns", "policy", "return", "external", "handoff", "help"]

class Intent(BaseModel):
    """Select one permitted store operation; only include parameters explicitly requested."""
    model_config = ConfigDict(extra="forbid")
    action: Action
    category: Literal["数码", "服饰", "家居"] | None = None
    keyword: str | None = Field(None, max_length=80)
    use: str | None = Field(None, max_length=60)
    spec: str | None = Field(None, max_length=60)
    budget: float | None = Field(None, ge=0, le=1e8)
    inStock: bool | None = None

WORDS = ("笔记本","运动鞋","太阳镜","手提包","背包","连衣裙","智能手表","手机壳","手机","平板","沙发","柜子","花盆","椅子","充电器","摄影配件","耳机","键盘","鼠标","音箱","充电宝","显示器","T恤","卫衣","衬衫","外套","夹克","裤","杯","台灯","毛毯","毛巾","床品","枕","收纳")
USES = ("通勤","运动","办公","游戏","阅读","旅行","学习","睡眠")
SPECS = ("主动降噪","降噪","无线","有线","轻量","防水","纯棉","黑色","白色","蓝色","保温","可调光")
EXTERNAL = r"外部|站外|全网|shopify|其他(?:店|商家)|别家"
ADD = r"加入|加到|放入|加购|放进"
QUOTE = r"结算|报价|下单|买单"
RETURN = r"(申请|提交|发起|办理).{0,4}退[货款]"
POLICY = r"售后|政策|规则|保修|质保|退货|退款|包邮|运费|配送范围|几天送"

ROUTER_PROMPT = (
    "你是商店意图路由器。输出一个符合给定结构的 Intent，参数只含本轮明确条件。"
    "关键词是商品类型，用途和规格分开。修改预算、试着再找、只看现货均属 search。"
    "指定款式比较用 compare，账户用 account，售后进度用 returns，售后咨询用 policy，"
    "明确要求办理退货用 return。站内默认，明确外部请求才用 external。"
)

def offline(message):
    lower = message.lower()
    routes = [
        ("handoff", r"人工|客服介入"),
        ("account", r"账号|账户|用户名|我是谁|绑定.*(?:店|账户)"),
        ("returns", r"(?:售后|退款|退货).{0,8}(?:进度|状态|到哪|怎么样|记录|多久到账)"),
        ("policy", r"(?:能不能|能否|可以|如何|怎么|能).{0,6}退|(?:申请|提交).{0,4}退[货款].*[吗？?]"),
        ("return", RETURN), ("policy", POLICY), ("external", EXTERNAL), ("add", ADD), ("quote", QUOTE),
        ("cart", r"购物[车袋]"), ("orders", r"订单|物流|签收|配送进度|发货|履约|快递|到哪"),
        ("compare", r"比较|对比|区别|哪款更|哪个好|比一比"), ("help", r"^(你好|您好|帮助|hello)[！!。]?$"),
    ]
    action = next((a for a, rx in routes if re.search(rx, lower, re.I)), "search")
    budget = re.search(r"(?:预算|不超过|最多|上限|控制在|降到|提高到|改成|改为|改到)[^\d]{0,8}(\d+(?:\.\d+)?)|(\d+(?:\.\d+)?)\s*(?:元|块)?(?:以内|以下|内)", message)
    stock = False if re.search("包括缺货|不限库存", message) else (True if re.search("有货|现货|有库存", message) else None)
    return Intent(action=action, category=next((x for x in ("数码","服饰","家居") if x in message), None),
        keyword=next((x for x in WORDS if x.lower() in lower), None),
        use=next((x for x in USES if x in message), None),
        spec=next((x for x in SPECS if x in message), None),
        budget=min(1e8, float(budget.group(1) or budget.group(2))) if budget else None, inStock=stock)

def ollama_intent(payload, metrics, timeout):
    endpoint = urlsplit(config.MODEL_URL)
    if (endpoint.scheme != "http" or endpoint.hostname not in {"127.0.0.1", "localhost", "::1"}
            or endpoint.username is not None or endpoint.password is not None):
        raise ValueError("Ollama structured routing requires a local loopback address")
    response = httpx.post(
        f"{endpoint.scheme}://{endpoint.netloc}/api/chat",
        json={"model": config.MODEL, "stream": False, "think": False, "format": Intent.model_json_schema(),
              "messages": [{"role": "system", "content": ROUTER_PROMPT},
                           {"role": "user", "content": payload}],
              "options": {"temperature": 0, "num_predict": 180}},
        timeout=timeout, follow_redirects=False, trust_env=False,
    )
    response.raise_for_status()
    body = response.json()
    metrics["tokens"] = body.get("prompt_eval_count", 0) + body.get("eval_count", 0)
    return Intent.model_validate_json(body["message"]["content"])


def choose(message, filters, metrics, *, timeout=18):
    if config.MODE == "offline" or (config.MODE == "auto" and not config.API_KEY):
        metrics["mode"] = "offline"
        return offline(message)
    metrics["mode"] = "live"
    payload = json.dumps({"历史筛选":filters, "本轮":message}, ensure_ascii=False)
    if config.MODEL_TRANSPORT == "ollama":
        return ollama_intent(payload, metrics, timeout)
    client = ChatOpenAI(model=config.MODEL, api_key=config.API_KEY, base_url=config.MODEL_URL,
                        temperature=0, timeout=timeout, max_retries=0)
    result = client.bind_tools([Intent], tool_choice="Intent").invoke([
        ("system", ROUTER_PROMPT + "调用 Intent 一次。"),
        ("user", payload)])
    metrics["tokens"] = (result.usage_metadata or {}).get("total_tokens", 0)
    if len(result.tool_calls) != 1 or result.tool_calls[0]["name"] != "Intent":
        raise ValueError("invalid model intent")
    return Intent.model_validate(result.tool_calls[0]["args"])
