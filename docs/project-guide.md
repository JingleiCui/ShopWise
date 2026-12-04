# ShopWise 项目与 AI 接手指南

现状快照为 2026-12-02，基准提交 `a2e38c9`。新接手者只拿到仓库即可按本文定位功能、重跑基线、继续实施。文中的历史结果对应当时的环境，后续发布应记录新提交及其实际结果。

## 1. 项目要做什么

ShopWise 是面向综合电商的对话购物助手。平台入口负责跨店搜索、需求澄清和商品比较；店铺入口负责本店导购、本人订单、物流、售后和店员接手。两条路径共享对话和任务，通过明确的店铺、SKU 和订单行贯通。用户已确认首版所用业务数据由本地生成或参考公开数据改造。授权商家接口是后续真实商业试点的入口。

完整目标、优先级、数据口径和上线门槛见 [产品 PRD](product-prd.md)。技术边界与阶段接口见 [技术实施方案](technical-design.md)，具体进度以 [实施计划](superpowers/plans/2026-12-02-shopwise-productization.md) 中的实跑记录为准。

## 2. 现在跑起来会看到什么

| 入口 | 当前行为 | 主要实现 |
|---|---|---|
| `/#/` 与 `/#/demo` | 开启演示后显示综合商城。本地目录、模拟购物车、报价、下单、付款和退款有可重放的演示流程。普通环境首页根据 `/api/storefront` 返回的开关选择商城或在线目录 | `web/src/views/StorefrontView.vue`、`web/src/features/demo/DemoStoreView.vue`、`CatalogSeed`、`CommerceService`、`ChatGateway` |
| `/#/discover` | 在线商品检索、详情、规格比较和助手抽屉。默认货架仍从阅读灯开始。在线助手公开选购与本人订单查询可在同一窗口进行，浏览器对话记录目前在组件内存中 | `web/src/features/discovery/DiscoveryView.vue`、`DiscoveryController`、`DiscoveryChat`、`agent-service/discovery.py` |
| `/#/merchant` | 合作店商品、报价与托管结账，以及买家绑定、订单、退货和人工服务。真实使用依赖店铺安装、授权和回调配置 | `web/src/features/merchant/MerchantView.vue`、`ShopifyBuyerBinding`、`MerchantCheckout`、`MerchantAssistant`、`MerchantReturnService`、`MerchantSupportService` |
| `/#/local` 与 `/#/discover?shop=cedar` | `SHOPWISE_LOCAL_FIXTURES=true` 时，本地首页支持搜索、比较、模拟报价付款、分包、退货退款和人工工单。店铺对话支持查本人订单及售后，恢复公开选购任务 | `LocalCommerceView.vue`、`LocalCatalog`、`LocalCheckout`、`LocalAfterSales`、V17–V21 |

### 前端目录

`web/src/main.ts` 注册页面路由。首页分流在 `views/StorefrontView.vue`；演示、在线发现、本地交易和商家分别在 `features/` 下。页头和页脚位于 `components/`，共享请求及状态在 `lib/`，通用样式在 `styles/`。浏览器测试位于 `web/tests/`。

### 合作店售后边界

`aftersales/returns` 内的 Controller 装配买家和店员 HTTP 入口，Service 处理退货申请、幂等与状态推进，Repository 持有店铺范围内的查询、行锁和审计写入。助手通过 Service 读取退货和剩余数量。退款回执刷新由 Shopify 集成负责。合作店工单位于 `aftersales/support`，同样通过 Controller、Service 和 Repository 分离路由、权限和 SQL。前端退货组件通过 `useMerchantReturns` 管理查询和提交状态。

### 运行链路与权责

- Vue 3、TypeScript、Pinia 和 Vite 组成 Web。浏览器从同源 `/api` 调用 Spring Boot。在线对话使用 `POST /api/v1/assistant/turn`，演示聊天使用 `POST /api/chat/stream`。两条入口的响应结构不同，接手时先读调用方及测试。
- Java 管理登录会话、CSRF、数据库权限、买家与店铺绑定、报价及业务写入。对话先由 `MerchantAssistant` 的规则判断是否属于店铺私有服务。私有查询在 Java 读库并返回结构化卡片。公开选购由 `DiscoveryChat` 调用 Python FastAPI `/discovery/turn`，LangGraph 提取条件并调用 Java 的目录工具。Agent 使用 PostgreSQL 检查点保存公开导购状态。
- `GET /api/v1/discovery` 为目录检索入口；详情和比较在同前缀下。合作店写入位于 `/api/v1/merchant`，Webhook 在 `/webhooks/shopify`。`ShopifyOrderInbox`、`ShopifyReconciliation` 与退款回执组件负责验签事件、补拉和核对。Java Flyway 迁移在 `commerce-api/src/main/resources/db/migration/`，基准提交包含至 V16 的迁移。
- 现有生产指引以单实例 Java、单实例 Agent 起步。可用性探针、结构化日志、数据库锁及有界容量已有实现。实际部署前还需接好反代、可观测性、告警和恢复演练。[API 契约](discovery.openapi.yaml) · [发布与恢复](release.md)

### 数据账本

| 数据 | 当前来源和意义 |
|---|---|
| 本地商品 | `commerce-api/src/main/resources/catalog.json` 中的 DummyJSON 快照，60 件商品、84 个 SKU。应用种入 PostgreSQL，目录有原始来源字段；中文描述、SKU 库存和价格经过演示加工。 |
| 在线商品 | Shopify Global Catalog 低频匿名查询已经联通过。它是公开商品查询来源；店铺归属、买家订单和支付仍走独立授权链路。eBay 适配器存在，需对应凭据和批准。 |
| 本地交易与客服 | 演示买家、店员、订单和物流、付款、售后操作均用于模拟。测试会写入数据库，应使用隔离实例。 |
| 合作店业务 | 本地集成测试固定 OAuth 和 Storefront 响应，并通过应用 Webhook 注入签名样例。真实开发店端到端联调、正式店交易及试点数据仍待验收。 |

## 3. 快速复现

Windows 在仓库根目录运行 `./shopwise.cmd doctor`，随后按 [本地开发文档](development.md) 选择 `init`、`start` 或 `demo`。macOS 用 `./shopwise` 执行同名子命令。环境依赖为 Python 启动器、JDK 17+、Node.js 22+、uv、PostgreSQL 17。PostgreSQL 可以由 Compose、原生工具或外部实例提供。

| 环境 | Web | Java | Agent | PostgreSQL |
|---|---:|---:|---:|---:|
| 默认本地 | 20173 | 20174 | 18082 | 15439 |
| 免费演示 | 25174 | 28083 | 28084 | 26439 |

免费演示打开 `http://127.0.0.1:25174/`，登录窗口可选两名隔离的演示买家。用“查最近订单”“这单能退吗”验证售后，再用不同品类验证搜索、比较和报价。当前免费演示的 `/#/discover` 会尝试在线 Shopify 查询。未来纯本地体验配置按 PRD 接入本地多店目录。端口冲突按 [固定端口登记](local-ports.md) 报告并退出。并行回归用单独的实例名和数据库，启动日志在 `.local/run/`。

| 要核对的内容 | 从哪里开始 |
|---|---|
| 前端构建 | `web` 目录执行 `npm ci`、`npm run build`。 |
| Agent 单测和离线评测 | `agent-service` 中运行 `uv run --frozen pytest -q`，再运行 `uv run --frozen python evaluate.py`、`evaluate_storefront.py`、`evaluate_discovery.py`（后二者同样通过 `uv run --frozen python`）。 |
| Java 数据库测试 | 隔离 PostgreSQL 上设置 `SHOPWISE_DB_TESTS=true` 和对应数据库连接。`commerce-api` 中运行 `./mvnw.cmd test`，macOS 用 `./mvnw test`。确认 Surefire 中没有因环境而跳过的数据库测试。 |
| 浏览器与完整发布回归 | 沿用 [交付验收](verification.md) 和 `.github/workflows/release-checks.yml` 的环境及入口。演示写入用例在隔离演示实例启用 `SHOPWISE_DEMO_E2E=1`。 |
| 真实模型与合作店联调 | 按 [沙箱联调](sandbox.md) 配置 Ollama 或云模型。授权开发店联调执行 `python scripts/sandbox_smoke.py --require-shopify-dev`，并按实际实例传入端口。 |

## 4. 历史证据与当前缺口

| 证据 | 已测结果 | 使用时的边界 |
|---|---|---|
| Java `target/surefire-reports` | 16 项通过，0 跳过。覆盖商务、Webhook、买家绑定等集成测试及目录辅助逻辑 | 本机生成目录。合作店的部分外部响应是固定样例 |
| `.local/final-playwright/.last-run.json` 与此前运行记录 | 浏览器回归 9 项通过 | 汇总文件只保留状态和失败记录，复验应归档完整运行摘要 |
| `.local/final-evaluate_storefront.py.json` | 商城离线 60/60，选购、结账、订单、账户、售后、人工各 10 例 | 规则和本地样例回归 |
| `.local/final-discovery-qwen.json` | Qwen3.5 9B 200/200，工具准确率 100%，关键失败 0 | 固定目录、模板组合、复用相同路由输入，共 105 次独立模型调用。此前用临时评测驱动做了复用，常规 CLI 可复跑同一任务集，调用次数和结果按新报告填写 |
| [双来源负载记录](load-test.md) | Windows 60/60、P95 5.68 秒；WSL2 60/60、P95 4.64 秒 | 20 并发、离线路由、固定延迟目录。生产模型和持续负载需重新验收 |
| `.local/final-commerce-metrics.json` | 样本 1 笔模拟确认订单及模拟付款，合作店核实已付为 0 | 样本用于核对统计链路，真实转化和客服效率仍需试点 |

`.local/` 和构建报告不会随 Git 分发。新机器以本文的快照了解背景，通过上述命令生成自己的证据。CI 工作流配置在仓库中，执行状态以对应 GitHub Actions 记录为准。

2026-12-03 加入对话内退货和人工工单。阶段结果、完整盲测、混合压测与 PostgreSQL 时间点恢复记录集中在同一页。[本地验收与恢复](local-acceptance.md) · [实施进度](superpowers/plans/2026-12-02-shopwise-productization.md#验收执行顺序与交接记录)

## 5. 接手顺序与交付记录

1. 先读 `AGENTS.md`、[PRD](product-prd.md) 和 [实施计划](superpowers/plans/2026-12-02-shopwise-productization.md)。核对当前分支、工作区差异和最近一份报告，再确定正在执行的任务编号。
2. 优先复用现有报价、退款、店员接手、会话和目录逻辑。先读正常调用入口及其回归用例，再修改业务规则。验证旧数据、匿名与买家切换、重试和跨店隔离。
3. 每完成一项，在实施计划记录状态、提交号、复跑命令和报告位置。遇到外部权限缺失，可继续完成本地适配、回归、体验部署和评估准备，并记录等待的真实前置条件。仅在相应环境取到证据后标记该环境已验收。
4. 平台接入按 [授权说明](platform-access.md) 处理。凭据放本机忽略提交的 `.env.local` 或部署密钥管理器。交接只记录配置名、授权状态、环境和验收结果。
