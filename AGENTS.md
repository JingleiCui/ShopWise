# ShopWise

## 接手项目

先读 [项目与 AI 接手指南](docs/project-guide.md)，再按任务查阅 [已确认的产品 PRD](docs/product-prd.md) 和 [实施与验收计划](docs/superpowers/plans/2026-12-02-shopwise-productization.md)。PRD 定义目标，当前完成状态以接手指南、代码和实际验收报告为准。

## 固定本地端口

Web 20173；Java 20174；Agent 18082；PostgreSQL 15439。免费演示 Web 25174、Java 28083、Agent 28084、PostgreSQL 26439。

Mac/Windows 保持同一宿主机端口。修改本项目端口时应同时更新运行配置、代理、Compose 映射、测试和文档，并核对 ShopWise 仓库的 `docs/local-ports.md`。端口被占用时提示并退出。

## 开发接手索引

| 查找内容 | 项目入口 | 用法 |
| --- | --- | --- |
| 产品与用户流程 | [product-prd.md](docs/product-prd.md) | 按已确认的用户场景界定本期目标。 |
| 系统架构 | [technical-design.md](docs/technical-design.md) | 核对 Web、Java、Agent 和数据存储的职责。 |
| 目录与实现入口 | [project-guide.md](docs/project-guide.md) | 按用户入口找到实际调用链和复跑命令。 |
| 验收与交接 | [2026-12-02-shopwise-productization.md](docs/superpowers/plans/2026-12-02-shopwise-productization.md) | 从阶段记录定位当前任务，对照 docs/local-acceptance.md 和实际差异继续。 |

接续开发时在现有任务或阶段记录中标明行为目标、相关入口、实跑结果和下一步。重构先固定旧行为，再用相同样例核对改动。
