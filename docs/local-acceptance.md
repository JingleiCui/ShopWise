# ShopWise 本地验收与恢复记录

2026-12-03。实测使用 Windows、PostgreSQL 17 和仓库自研模拟目录 `synthetic-v1`。启动、权限、数据结构见 [技术方案](technical-design.md)。本页记录可复现的本地验收，真实商家验收等待授权。

## 对话中提交售后

V22 已通过 Vue 构建、OpenAPI 校验、隔离数据库 Java 21 项，以及本地浏览器 4 项。购买场景验证同一订单的分包、在对话里确认退货、回复退款、在对话里确认关联规格的工单、回复和重新打开。用另一买家的登录态重放该工单请求返回 `404`。软硬件配置和复跑命令见 [本地多店复跑](technical-design.md#本地多店复跑)。详细报告在 `.local/conversation-verify/`。

## 完整盲测及持续负载

先构建当前工作区并关闭项目对外商品来源。以下命令在 Windows 下启动隔离实例，固定生产及免费演示端口仍按项目登记。若其他本地任务正在使用 Ollama，请在独占模型时段测量。各命令均从仓库根目录运行。

```powershell
$env:SHOPWISE_LOCAL_FIXTURES = 'true'
$env:SHOPIFY_ENABLED = 'false'
$env:EBAY_ENABLED = 'false'
$env:QWEN_TRANSPORT = 'ollama'
$env:QWEN_MODEL = 'qwen3.5:9b'
py -3 scripts/dev.py start --project shopwise-local-acceptance --db-port 25439 --api-port 28081 --agent-port 28082 --web-port 25173
```

在另一个终端冻结数据。套件按导购、客服、跨阶段各 50 个任务，每任务独立会话测三次，合计 450 次，不复用模型答案。期望商品来自固定目录；订单、写入与重放从授权 HTTP 重新读取核实。普通搜索和订单自助页记录 API 延迟对照。该数据是合成验收任务，真实用户效率需要单独测试。

```powershell
py -3 scripts/evaluate_local_acceptance.py --freeze --suite .local/local-acceptance/holdout.json
py -3 scripts/evaluate_local_acceptance.py --port 25173 --suite .local/local-acceptance/holdout.json --report .local/local-acceptance/holdout-report.json --warm-ollama
py -3 scripts/load_local_acceptance.py --port 25173 --seconds 1800 --warm-ollama qwen3.5:9b --report .local/local-acceptance/load-final-30m.json
```

任务冻结 SHA-256 为 `1de44412f43872c068530f47fcd2b3b60f9c6f038c88ef1ef53edbce259318b9`。压测每 12 秒用 20 个独立会话同时发起 6 次模型导购、8 次私有物流查询和 6 次普通搜索。首批单独记录，随后预热并计时 1,800 秒。模型回退和无有效候选均计为失败。进度写入对应 JSON，`finished: true` 表示已经完成采样和汇总。压测门槛成功率 ≥99%，导购、私有与直搜 P95 分别 ≤8 秒、2 秒、500 毫秒。盲测每组成功率 ≥90%、工具正确率 ≥95%，关键失败必须为零。

初探冷启动未预热，10 批导购请求全部触发模型超时（0/60），私有 80/80、直搜 60/60。另一次热态预跑中的背包用例预算低于合成目录最低价，会把正常的空结果计为失败。该预跑停止后，用正确预算继续正式验收。两次预跑记录保存在 `.local/local-acceptance/load-realtime.json` 和 `load-warm-pilot.json`。

### 完整盲测结果

完成 150 题×3 轮，共 450 次。导购与跨阶段的 330 次模型轮次全部通过本机 Qwen3.5 9B 实际推理。报告关键失败 0。质量门槛未通过，报告保存在 `.local/local-acceptance/holdout-report.json`。

| 分组 | 试次通过 | 工具断言正确率 | 首轮通过率 | 三轮全通过率 |
|---|---:|---:|---:|---:|
| 导购 | 120/150 | 80.00% | 80% | 80% |
| 客服 | 150/150 | 100.00% | 100% | 100% |
| 跨阶段 | 120/150 | 92.75% | 80% | 80% |

60 次失败集中在保温杯和瑜伽垫的检索。前者把商品名中已包含的规格重复拼入搜索，后者缺少词汇映射。自动化评分依据商品候选、归属、订单状态及重放回执。普通商品接口与订单自助 API 的 P95 分别为 27.9 和 29.4 毫秒，只统计接口调用时间。

修复了重复规格和词汇映射后，在新的隔离库复测这两类商品。导购 30/30、跨阶段 30/30，66 次真实模型调用，无降级及关键失败。Agent 单测 10/10，既有离线导购 200/200。该项为已见失败用例的回归，完整盲测原始成绩保留。

```powershell
py -3 scripts/evaluate_local_acceptance.py --port 25173 --suite .local/local-acceptance/holdout.json --report .local/local-acceptance/recall-regression.json --warm-ollama --title 保温杯 --title 瑜伽垫
```

### 20 并发持续负载结果

实跑 1,800 秒，150 批，合计 3,000 个计分请求。有效成功率 **84.3%**，未达到 99% 门槛。471 次失败均为 Qwen 请求超时后的离线路由回退。报告在 `.local/local-acceptance/load-final-30m.json`，Java 与 Agent 的对应请求日志在 `.local/run/shopwise-local-acceptance/`。

| 路径 | 有效成功 | 成功请求 P95 | 全部请求 P95 |
|---|---:|---:|---:|
| 真实模型导购 | 429/900 | 4.531 秒 | 5.393 秒 |
| 私有物流查询 | 1,200/1,200 | 27.1 毫秒 | 27.1 毫秒 |
| 普通搜索 | 900/900 | 19.6 毫秒 | 19.6 毫秒 |

该运行的首批发生在盲测后，模型已驻留，仍有 4/6 导购请求超时。冷启动证据来自另外的预跑。正式负载使用商品映射修复前的版本，三条压测提示均有对应商品。当前本机模型服务需要补并发推理容量或明确入口流量限制，再按同一负载复测。独立的订单查询和普通搜索在模型过载期间保持可用。

## PostgreSQL 时间点恢复

本地实测 **RPO 0.96 秒，RTO 19.44 秒**。脚本生成独立数据库和备份，归档 WAL，在下单后打恢复点，再创建一笔用于验证的后续订单。故意中断源库，通过物理备份与 WAL 恢复到该点并重启 ShopWise。恢复前订单可核验，恢复点之后的测试订单按预期缺失。原浏览器会话能读取公开任务快照，LangGraph 能延续预算修改，报价重放返回原订单且付款事件只有一条，其他买家仍无法读取订单。报告在 `.local/local-acceptance/pitr-02/result.json`。

```powershell
py -3 scripts/rehearse_local_recovery.py --pg-bin <PostgreSQL-17-bin> --output .local/local-acceptance/pitr-next
```

演练需要含 `pg_basebackup` 的完整 PostgreSQL 17 工具及可用的 27439、29081、29082、27173 临时端口。输出目录需使用新的名称。备份和 WAL 留作验证证据，源库及恢复库分别停机。云上托管 PostgreSQL 恢复和真实商家回调另按其环境执行。[发布恢复要求](release.md#数据库恢复演练)
