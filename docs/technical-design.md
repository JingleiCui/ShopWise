# ShopWise 技术实施方案

2026-12-02 · 适用于已确认的 PRD。先读项目接手指南定位当前版本，再用实施计划判断下一项任务。[接手指南](project-guide.md) · [产品 PRD](product-prd.md) · [实施与验收](superpowers/plans/2026-12-02-shopwise-productization.md)

## 系统边界

Vue 通过同源 Java API 加载目录、对话和订单。Java 负责身份、价格库存、店铺归属、任务持久化及业务动作。Python LangGraph 只接收公开选购的上下文和候选引用。任务数据与业务回执存入 PostgreSQL。跨店商品引用使用 `provider + shopId + variantId`，店铺范围内的订单及订单行使用内部 ID。显示订单号可能跨店重复。涉及私有信息的查询由 Java 校验买家及店铺后返回。

## 实施顺序与接口

| 阶段 | 实现契约 | 测试与交接 |
|---|---|---|
| P0-01 | 生成本地业务清单。输入为 `dataVersion`、固定随机种子、带时区的业务时钟。清单包含店铺、SKU、政策、订单及场景断言。通过独立 Flyway 表及显式配置载入。使用 Java 登录身份访问只读订单基线，目录公开。 | 比较相同输入的字节哈希。验证数据引用、区间和数量。隔离 PostgreSQL 重复导入，校验保留已有库存变更。HTTP 验证商品检索和本人订单。 |
| P0-02 | 把本地目录接入 `CatalogProvider`，公开检索、查详情和比较使用同一 SKU 引用。Vue 平台与店铺入口共用对话和结构化卡片。`POST /api/v1/assistant/turn` 可带 `taskId`、`shopId`，`GET /api/v1/assistant/tasks/{id}` 恢复任务。匿名任务使用服务端会话归属，登录迁移当前会话的公开任务。私有业务卡按当前身份复查。 | 验收浏览器跨店选择、切到查单、刷新和返回比较。确认旧请求兼容、未知运费提示、歧义引用需要重选。Java、Python、Vue 和 OpenAPI 同步更新。 |
| P0-03 | 报价落库，绑定店铺、买家、SKU、数量、币种、金额及有效期。确认事务锁定报价及目标库存，核验当前状态后扣库存并写入唯一订单及事件。重复确认返回原回执，改价、缺货和过期要求重新报价。 | 并发双确认、他人报价、只读店和历史报价回归。核对回执、库存差量和订单事件。 |
| P0-04 | 本人订单读取按店铺和买家收窄。分包记录引用订单行。已成交订单使用原政策版本；退款以核实回执记录。工单保存任务、店铺、可选订单行和事实引用，由买家确认后提交。 | 走通买前查政策、购买、分包、政策更新、部分退货和退款。覆盖重复或乱序事件、退款差额、缺政策和店员范围。 |
| P0-05 | 用 150 个独立任务、每题三轮评价型号选购、客服和跨阶段。锁定数据版本、评分断言、模型版本和调用次数。链路按请求 ID 记录有效结果、降级、成本及时延。 | 分组成功率 ≥90%、工具准确率 ≥95%、关键错误为零。用真实模型跑 20 并发 30 分钟，独立统计冷启动和热态。使用 PRD 门槛检查 P95、成功率、RPO 与 RTO。 |
| P0-06 | 邀请体验使用隔离买家与可写数据，默认 24 小时会话、活动后 7 天清理。体验库可重置。商家使用开发店验证真实接口，再进入有授权的正式试点。 | 双浏览器隔离、过期清理和恢复。分别保留自动化、真人、开发店与正式店证据。 |
| P1-01 | 从已有业务事件聚合任务完成、72 小时重开、人工耗时、核实付款、退款和单次成功成本。 | 用手算样本核对指标，覆盖归因时间窗口、重复事件、未成熟观察期和零分母。 |

## P0-01 具体落点

- `scripts/generate_local_catalog.py` 生成和校验按版本排序的 UTF-8 清单。固定输入可复现，运行记录保留 SHA-256。通过同款公开规格和独立商家 SKU 模拟跨店比较。明确演示价格、库存和物流来源。
- Java 在 `SHOPWISE_LOCAL_FIXTURES=true` 且开发环境时读取清单。Flyway 创建 `local_shop`、`local_sku`、`local_policy`、`local_order` 及关联表。种子导入使用事务和稳定主键。库存、订单状态等业务值由业务表维护，重复导入保留现值。
- 基线 HTTP 走 `/api/v1/local/shops`、`/api/v1/local/offers` 和 `/api/v1/local/orders`。第三个接口使用现有登录会话，买家归属来自服务端。Web 基线页使用同一数据源完成搜商品、比较、看本人订单，供后续与 Agent 对照。

## 执行记录

每项先运行目标回归，再跑受影响的已有测试。阶段记录保存日期、Git 基准、环境、命令、用例数和报告路径。检查成功标记通过，未运行的门槛注明原因。工作区报告放 `.local/`，文档保留可跨机器执行的命令及简要结果。默认端口以项目登记为准，写入测试使用隔离实例。[验证命令](verification.md) · [固定端口](local-ports.md)

## 本地多店复跑

以下为 Windows 隔离实例。macOS 使用 `python3`，并在 shell 设置相同环境变量。完整旧版商城购买回归使用新的 `--project` 名称，以隔离历史聊天和订单。先构建当前 Java 产物，首次构建和工具配置按 [本地开发](development.md) 执行。

```powershell
$env:SHOPWISE_LOCAL_FIXTURES = 'true'
$env:SHOPWISE_DEMO_ORDERS = 'true'
$env:AGENT_MODE = 'offline'
$env:SHOPIFY_ENABLED = 'false'
$env:EBAY_ENABLED = 'false'
py -3 scripts/dev.py start --project shopwise-local-verify --db-port 25439 --api-port 28081 --agent-port 28082 --web-port 25173
```

打开 `http://127.0.0.1:25173/#/local`，用现有开发买家登录。自动验收在 `web` 目录运行以下命令。Java 数据库回归使用该测试库连接，设置 `SHOPWISE_DB_TESTS=true` 并在 `commerce-api` 执行 `./mvnw.cmd test`。

```powershell
$env:SHOPWISE_LOCAL_WEB_URL = 'http://127.0.0.1:25173'
$env:SHOPWISE_DEMO_WEB_URL = "$env:SHOPWISE_LOCAL_WEB_URL/#/demo"
$env:SHOPWISE_DEMO_E2E = '1'
npx playwright test tests/local-commerce.spec.ts tests/storefront.spec.ts --workers=1
```

用 `py -3 scripts/generate_local_catalog.py --output .local/local-fixtures-check.json` 生成副本，与应用资源比较 SHA-256。`synthetic-v1` 的 SHA-256 为 `1bf95426a6875682e5aa92dd50dae0593a00a98ff1db755297eafa3b32904d68`。数据内容更新时使用新版本。`LocalFixtureIntegrationTest` 修改一笔库存、重跑种子并确认保留修改，测试事务随后回滚。

公开任务 V18 只保存公开候选、条件、匹配和证据摘要。Java 从当前浏览器会话派生平台与店铺任务 ID，登录和退出仅携带公开任务引用。恢复接口再次校验会话和店铺范围，过期数据由定时任务清理。订单、包裹和退款记录每次实时按买家和店铺读取。

本地 V19 报价用 `buyer + requestId` 去重，报价与具体店铺 SKU 对应。报价有效期 10 分钟，金额以分保存。确认时先锁报价，再锁 SKU，复校价格、币种、运费、库存和报价有效期。模拟环境将确认付款、建单、写购买时政策和支付事件放入同一事务。确认回执可以重放，价格或库存变化时需要新报价。测试配送覆盖杭州、上海、北京、深圳、拉萨、乌鲁木齐。配送时限支持数字天数，周几或日期表达暂标为待核查。

## 本地履约与人工处理

V20–V22 加入退货状态、模拟退款回执、工单事件与对话关联。买家只能读写本人订单，店员只能处理自己的店铺。开发店员 `staff` 对应青杉百货，`staff2` 对应港湾精选。新订单按货品数量分包，重复发货请求返回同一包裹。买家逐包裹收货。退货根据成交时政策版本、已签收数量和已占用的退货数量判断。店员按审核、收退货、退款的顺序操作，退款金额从原订单行计算。

对话中选择本人订单后，助手卡在显式确认时调用 `POST /api/v1/assistant/orders/{id}/{returns|support}`。Java 按当前登录买家、会话派生的店铺任务 ID 和该店当前选中订单核对请求，在同一成交服务内再次校验资格，使用请求 ID 重放回执。退货记录关联任务与订单行，工单可选关联订单行。对话只在当前会话显示私有卡，持久化公开恢复快照不带业务卡。普通订单页仍可独立办理。[OpenAPI](discovery.openapi.yaml)

| 操作 | 本地 API，前缀 `/api/v1/local` |
|---|---|
| 订单详情与买家操作 | `GET /orders/{id}`、`POST /orders/{id}/parcels/{parcel}/receive`、`POST /orders/{id}/returns` |
| 店员履约与售后 | `GET /staff/orders/{id}`、`POST /staff/orders/{id}/ship`、`GET /staff/returns`、`POST /staff/returns/{id}/{action}` |
| 本人提交和重开工单 | `POST /orders/{id}/support`、`POST /orders/{id}/support/{ticketId}/reopen` |
| 本店回复和关闭工单 | `GET /staff/support`、`POST /staff/support/{id}/reply`、`POST /staff/support/{id}/close` |

## 真实模型联通复跑

保持本地产品化 Java 目录运行。进入 `agent-service`，使用测试实例的 `COMMERCE_URL`，模型配置按 [沙箱说明](sandbox.md)。两例分别覆盖三店检索和单店范围，允许在测量前预热。该脚本用于验证模型到目录的真实调用，150 题×3 次的独立盲测另行执行。

```powershell
$env:COMMERCE_URL = 'http://127.0.0.1:28081'
$env:QWEN_TRANSPORT = 'ollama'
$env:QWEN_BASE_URL = 'http://127.0.0.1:11434/v1'
$env:QWEN_MODEL = 'qwen3.5:9b'
uv run --frozen python evaluate_local_smoke.py --warm-ollama --report ../.local/live-catalog-smoke.json
```
