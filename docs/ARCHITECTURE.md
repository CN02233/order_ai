# 技术架构与 API 契约

日期：2026-12-02
范围：T9 最终状态（含人工接管与 RESOLVED 流转）

---

## 1. 组件与调用链

```
浏览器 (Vue 8082)
   │  /api/*                         ← vue.config.js 代理 → http://localhost:8081
   ▼
Spring Boot (8081)
   ├─ 业务 API：orders / products / refunds / shipments / inquiries / customers
   └─ ChatController：会话/消息/转人工/SSE 中继
        │  HTTP POST {app.ai.base-url}/chat/stream   （JSON，非 SSE）
        ▼
Python FastAPI (8000)
   └─ POST /chat/stream → Groq SDK (openai/gpt-oss-120b) → SSE 逐块回传
```

- **Java→Python** 用 `java.net.http.HttpClient`，固定 `HTTP_1_1`（JDK 默认 h2c 升级会被 uvicorn 拒绝，
  导致 422/IOException）。连接 3s / 读 20s；Python LLM 超时 15s，Java 读超时更长以免先超时。
- **Python→浏览器** 的 SSE 由 Java 中继：Python 返回 `text/event-stream`，Java 原样转发事件给浏览器。
- **Python 不直连业务数据库**：Java 把订单/商品作为「不可信展示快照」放进 `ChatStreamRequest.orders`
  / `.products`，Python 只用于组织提示词。上下文键必须是 `orders`（不是 `customer_orders`），
  否则真实订单被静默丢弃。

## 2. 数据模型（三表咨询 + 两表会话）

- 咨询（T7）：`inquiries`（当前业务态）、`inquiry_analysis`（只追加分析历史）、
  `inquiry_handling_record`（只追加人工处理历史）。`current_analysis_id` 是逻辑引用。
- 聊天（T9）：`chat_sessions`、`chat_messages`。`chat_messages.sequence` 唯一
  `(session_id, sequence)`，保证顺序与幂等；`sender_type ∈ CUSTOMER/AI/HUMAN/SYSTEM`，
  `message_type ∈ TEXT/INTENT/STATUS/ERROR`，`processing_status ∈ PENDING/SUCCESS/FAILED`。
- 会话与咨询用 `inquiry_id`、`analysis_id` 逻辑桥接，不建物理外键，聊天数据独立生命周期，不被级联删除。
- 完整 DDL 与执行历史见 `docs/DATABASE_SCHEMA_AND_MIGRATIONS.md`。

## 3. 状态机

- 咨询 `status`: `PENDING → IN_PROGRESS → WAITING_CUSTOMER / RESOLVED / CLOSED`（历史可为 NULL）。
- 会话 `status`: `ACTIVE ⇄ WAITING_HUMAN → RESOLVED → ACTIVE`；`CLOSED` 保留但无 API 置位。
  - `resolve`: 仅 WAITING_HUMAN → RESOLVED；重复 resolve 幂等（不写消息）；ACTIVE/CLOSED 返回 409。
  - `resume-ai`: WAITING_HUMAN/RESOLVED → ACTIVE。
- AI 字段写入唯一入口 `AnalysisFieldApplier`：HUMAN 优先；RULE_BASED 的 null priority 不写主表；
  AI 快照 `ai_category` 只在当前版本胜出时刷新。

## 4. SSE 事件契约

`POST /api/chat/sessions/{id}/messages/stream` 与 `/messages/retry` 返回 `text/event-stream`：

| event | data | 含义 |
|---|---|---|
| `status` | `{"status":"thinking"}` / `{"status":"waiting_human"}` | 处理状态；接管后只回 waiting_human |
| `delta` | `{"content":"..."}` | 逐块文本，前端累加显示 |
| `intent` | `{"category":...,"priority":...,"analysis_source":...}` | 本轮意图快照 |
| `done` | `{"message_id":...,"analysis_status":"SUCCESS"}` | 完成 |
| `error` | `{"code":"...","message":"..."}` | 安全错误码，无堆栈 |

前端 `src/utils/markdown.js` 只渲染安全子集（转义原始 HTML）；`streamSeq` + `AbortController`
防止旧流覆盖新流；retry 走 `/messages/retry`，不重新插入客户消息。

## 5. 错误码与安全

- 超时：`LLM request timed out` → 客户看到「AI request timed out. Please try again.」
- 无效 Key / SDK 错误：`LLM request failed` → 「AI service is unavailable. Please try again.」
-  illegal 分类/置信度：按 AI 失败处理，入 FAILED 历史，不改 current。
- 日志只记录 `source=AI reply_chars=...`、HTTP 状态、request id；不含 Key、客户正文、原始模型响应。
- `.env` 被 gitignore；`.env.example` 只含占位符（`GROQ_API_KEY=`、DB 口令 `CHANGE_ME`）。

## 6. 并发与一致性

- 版本号：`inquiry_analysis.max(version)+1`；分配时用 `PESSIMISTIC_WRITE` 锁 `inquiries` 行。
- 完成阶段再次锁行并按版本守卫 `current_analysis_id`、`analysis_status` 与 AI 字段，
  乱序完成时旧结果不能覆盖新结果。
- `begin` 与 `complete` 是短 `REQUIRES_NEW` 事务，HTTP 调用期间不持有数据库事务。
- 咨询创建：普通完整性错误不再误报 `Concurrent inquiry creation`；只有真实唯一键冲突才映射并发冲突。

## 7. 配置速查

| 项 | 值 | 位置 |
|---|---|---|
| Groq 模型 | `openai/gpt-oss-120b` | `python-api/.env` 的 `GROQ_MODEL` |
| Python LLM 超时 | 15s | `LLM_TIMEOUT_SECONDS` |
| Java 连接/读超时 | 3s / 20s | `application.yml` `app.ai.*` |
| Java→Python 地址 | `http://127.0.0.1:8000` | `application-local.yml`（gitignore） |
| Vue API 代理 | `http://localhost:8081` | `vue.config.js`（`BUSINESS_API_URL` 可覆盖） |
| 分页上限 | 100 | `config/PageableConfig.java` |

## 8. 网络说明（T9-8）

本机直连与当前 `HTTPS_PROXY` 访问 `api.groq.com` 返回 403；用户 v2ray 本地代理 `127.0.0.1:10808`
返回 200。Groq SDK 不读取环境代理，联调时只在隔离 Python 进程用临时 `sitecustomize` 注入
`httpx.Client(proxy=...)`，项目代码与真实 Key 均未修改。生产部署需明确网络出口或 SDK 代理配置。

## 9. 测试分层

- Java：H2 MODE=MySQL、MockMvc、本地 `HttpServer` stub Python；254 tests。
- Python：mock Groq client，不访问真实 Key；57 tests。
- Vue：Jest + axios/fetch mock；15 suites/341 tests（含客户页订单自动加载的 3 条回归）。
- 真实 Groq 联调与自动化 Mock 分开记录，见 `outputs/T9_final_acceptance_report.md`。
