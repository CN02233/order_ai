# Order AI 客服系统需求规格与实现对照

日期：2026-12-02
版本：最终（T1–T9 全部落地，T9-8 已验收）
对应报告：`outputs/T1_*.md` – `outputs/T9_final_acceptance_report.md`

> 本文件是需求到实现的对照总览。逐阶段的验证细节、证据与截图说明见 `outputs/` 下对应报告；
> 本文件不重复粘贴，只保留可追溯的需求编号、边界与当前状态。

---

## 1. 系统定位

Order AI 是一个订单/库存/退款闭环 + 客户咨询自动化系统，三端独立：Python FastAPI（分析/AI）、
Spring Boot（业务/规则/会话编排）、Vue 2（客服工作台 + 客户咨询页）。

 invariant（不可违背的业务不变量）：
- 退款申请只记录人工决策，绝不自动出款；库存只在实物验收时增加。
- 订单主流程单向：`PROCESSING → SHIPPED → DELIVERED`，`CANCELLED` 仅从 `PROCESSING` 进入。
- 任何库存变动都经 `InventoryService` 行锁 + `stock_movements` 台账同事务写入。
- AI 分析/回复失败时返回安全错误码，不伪造结论；客户消息不丢、不重、不改会话状态。

## 2. 需求编号与状态

| 编号 | 需求 | 状态 | 实现要点 |
|---|---|---|---|
| T1–T3 | 库存/订单/退款闭环业务规则 | 已交付 | 预留/释放、退款上限、人工审核、部分收货、货件时间线 |
| T4–T6 | 幂等、分页、并发、客服工作台 | 已交付 | `Idempotency-Key`、Pageable 上限 100、行锁、Modal 表单 |
| T7 | 咨询三表模型与状态流转 | 已交付 | `inquiries` 当前态 + `inquiry_analysis`/`inquiry_handling_record` 只追加历史 |
| T7-2 | `analysis_status` 语义一致 | 已交付 | NULL/历史态不伪造 SUCCESS；来源/优先级契约校验 |
| T7-4 | AI 开始与咨询删除并发 | 已交付 | `begin` 行锁 + 版本守卫，乱序完成不能覆盖新结果 |
| T7-6 | 新建咨询状态初始化 | 已交付 | 创建即 `PENDING`；历史 NULL 语义不变 |
| T8-1 | 独立客户咨询页 + 可选订单关联 | 已交付 | V10 可空 `order_id`/`order_number`；工作台展示单号/未关联 |
| V11 | 修复本地 schema drift | 已交付 | 4 个创建字段改可空；普通完整性错误不再误报并发冲突 |
| T9-0–T9-4 | 多轮实时 AI 客服 + SSE | 已交付 | `chat_sessions`/`chat_messages`、Groq 多轮、SSE `status/delta/intent/done/error` |
| T9-5/6 | 客户咨询页聊天 UI | 已交付 | `fetch + ReadableStream` 解析 POST SSE、retry 不重复客户消息、最小安全 Markdown |
| T9-7 | 客服工作台人工接管 | 已交付 | 客服队列（WAITING_HUMAN 优先）、人工回复、恢复 AI |
| T9-7.1 | 补齐 `RESOLVED` 状态流转 | 已交付 | `resolve` 幂等、CLOSED/ACTIVE 返回 409；客服端「标记已解决」 |
| T9-8 | 真实端到端联调与最终验收 | 已验收 | 真实 MySQL + 真实 Groq，场景 A–E + 异常 7 项全通过 |

## 3. 关键功能需求

### 3.1 咨询分析与降级（T1–T7）

- `POST /analyze-inquiry` 优先调用 Groq 分类；缺 Key/超时/SDK 错误/非法 JSON/非法分类/越界置信度
  一律视为 AI 失败，透明降级到确定性关键词分类。
- 响应形状恒定：`category`、`confidence`、`needs_human_review`、`suggested_reply`、
  `analysis_source`（`AI`/`RULE_BASED`）、`error_message`。
- 只有 `REFUND`/`COMPLAINT`/`OTHER` 需要人工复核；`confidence` 是模型自评，不是校准概率。
- AI 必须带 `LOW/MEDIUM/HIGH/URGENT`；`RULE_BASED` 的 priority 必须为 null；非法组合入 FAILED 历史且不改当前行。
- 分析历史只追加，版本号按 `max(version)+1`，`current_analysis_id` 为逻辑引用不建物理外键。

### 3.2 实时 AI 客服（T9）

- 客户以邮箱为唯一身份；按邮箱自动加载订单，可单选关联到会话；无订单也能咨询。
- 会话状态：`ACTIVE`、`WAITING_HUMAN`、`RESOLVED`、`CLOSED`。
  - 转人工：`ACTIVE/RESOLVED → WAITING_HUMAN`，写 SYSTEM 消息与 ASSIGN 记录，AI 停止回复。
  - 人工回复：仅 `WAITING_HUMAN` 可写 HUMAN 消息。
  - 解决：`WAITING_HUMAN → RESOLVED`，重复解决幂等；`CLOSED`/`ACTIVE` 返回 409。
  - 恢复 AI：`WAITING_HUMAN`/`RESOLVED → ACTIVE`。
  - `CLOSED` 保留但无 API 置位。
- SSE 事件：`status`/`delta`/`intent`/`done`/`error`；浏览器用 `fetch + ReadableStream` 逐块解析。
- 断流/失败：客户消息已落库，后台仍写完整 AI 回复；retry 基于最后一条客户消息，不插入重复。
- 客服队列：`GET /api/chat/sessions/agent?status=WAITING_HUMAN`，等待会话优先。
- 客户侧靠 5 秒轮询接收人工回复（不引入 WebSocket）；流式/忙碌时跳过轮询避免竞态。

### 3.3 业务边界（不可越界）

- 不新增 Redis/MQ/WebSocket；Python 不直连业务数据库；不输出真实密钥；不自动提交 Git（按阶段指令）。
- 场景 E 边界：客户文本说「I want to speak to a human」不会自动转人工，需点击已有转人工动作
  （自动文本触发不在现有契约内，作为未解决项保留待产品确认）。

## 4. 验收结论（T9-8）

- 真实联调：场景 A（订单查询）/B（商品库存）/C（多轮+刷新恢复）/D（退款流程，不执行退款）/
  E（转人工全链路）全部通过；异常 7 项（超时、无效 Key、SSE 中断、重复发送、失败重试、
  历史加载失败、接管后客户发消息）全部通过。
- 自动化：Java 254/0 fail/3 skip；Python 57；Vue 15 suites / 341 tests（以最新前端仓库
  `npx jest --runInBand` 实测为准，含客户页订单自动加载的 3 条回归）；生产构建与两仓
  `git diff --check` 通过。
- 真实 Groq 联调与自动化 Mock 测试严格分开记录，不混为一谈。
- 验收结论：**核心业务能力有条件通过**。上线前须处理：清空敏感样例值、用 IDE 重启旧服务、
  确认 Groq 出口代理策略、产品确认是否要「文本自动转人工」。详见 `outputs/T9_final_acceptance_report.md`。

## 5. 文档索引

- `docs/ARCHITECTURE.md` — 架构、调用链、API 契约、错误码、并发与配置。
- `docs/DATABASE_SCHEMA_AND_MIGRATIONS.md` — DDL/CUD 留档与迁移执行历史。
- `README.md` — 运行、测试与 API 总览。
- `outputs/` — T1–T9 逐阶段验证报告与最终验收报告。
