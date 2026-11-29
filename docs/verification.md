# ShopWise 交付验收

## 购物和售后

- 在隔离实例运行 `web/tests/storefront.spec.ts`。用 `SHOPWISE_DEMO_WEB_URL` 指定该实例并设置 `SHOPWISE_DEMO_E2E=1`。测试会实际增加演示订单及退货记录，应用应以 `SHOPWISE_DEMO_ORDERS=true` 启动。
- 验收包含跨品类搜索、对比、查单后回到购物、报价确认和重放、模拟付款、店员发货、物流查询、买家收货、授权退货、刷新后查看回执、模拟退款、标记已解决和人工回复。另一个测试验证买家间的订单隔离。
- `SandboxBindingTest` 在 PostgreSQL 和 Spring 的真实测试服务上复现合作店流程。外部 OAuth 和 Storefront 响应用固定样例，Shopify 订单和退款通过真实应用 Webhook 入口注入签名事件。测试核验账号绑定、重复回调、报价后的托管结账、买家归属、退货、退款核实以及统一对话。
- 有授权开发店后，先运行 [开发店联调](sandbox.md)，再用实际 Shopify 买家完成一次测试付款、发货、收货后售后及退款。真人体验验收采用 5 名首次使用者，分别完成跨品类选购、查本人订单和售后发起，每项至少 4 人无需指导完成。

## 离线与模型评测

- 在 `agent-service` 目录运行 `uv run --frozen pytest -q`、`uv run --frozen python evaluate.py`、`uv run --frozen python evaluate_storefront.py` 和 `uv run --frozen python evaluate_discovery.py`。
- 按 [真实模型运行说明](sandbox.md) 执行导购的全量 200 条报告。任务通过率门槛为 90%，工具准确率门槛为 95%，关键失败必须为 0；模型回退计为失败。导购的目录样例用于可复现评分，真实 Shopify 目录还需单独做联通检查。

## 交易与客服指标

从目标 PostgreSQL 实例只读执行 `psql -X -v ON_ERROR_STOP=1 -v days=7 -f scripts/commerce_metrics.sql`。按报价创建窗口统计其后观察到的结果，窗口默认为七天。

- 演示购物指标使用对话中产生的报价 ID 关联订单和模拟付款事件。同一报价的多次展示或确认只计一次。
- 演示客服统计结构化服务回复、买家点「问题已解决」的回复、转人工和同会话同日同类重复查询。同类重复查询是一项排查信号。真人客服解决率和用户满意度需在试点期间采集。
- 合作店报价确认会记录发出的托管结账链接。已支付关联要求 Shopify 的订单同步携带系统生成的结账引用，并匹配店铺、买家、时间窗口及已发出的链接。重复事件按订单去重。外部目录跳转不会产生已支付订单计数。
- 真实流量灰度在授权商家与观测环境就绪后开展。比较任务完成率、重复咨询与可核实的已付订单，确认数据口径再计算转化或收入。
