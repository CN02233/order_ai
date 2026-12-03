# Architecture

This document describes the architecture as it exists in the current `main` branches of the two repositories. All endpoints, table names and flows below were checked against the code.

## 1. System Architecture Diagram

```mermaid
flowchart TB
    Customer[Customer browser] -->|/api/* via dev proxy 8082 -> 8081| SpringBoot
    Agent[Agent browser] -->|/api/chat/sessions/agent| SpringBoot

    subgraph Frontend["Frontend - Vue 2.7 (port 8082)"]
        Customer
        Agent
    end

    subgraph Backend["Backend - Spring Boot (port 8081)"]
        SpringBoot["ChatController + Business Controllers"]
        Services["ChatSessionService / ChatStreamService / Business Services"]
        SpringBoot --> Services
    end

    subgraph AIService["AI Service - Python FastAPI (port 8000)"]
        Route["POST /chat/stream"]
        Prompt["Multi-turn prompt builder"]
        GroqClient["Groq SDK client"]
        Route --> Prompt --> GroqClient
    end

    subgraph Data["Persistence - MySQL 8"]
        BusinessTables["orders / products / refund_requests / shipments ..."]
        ChatTables["chat_sessions / chat_messages"]
        InquiryTables["inquiries / inquiry_analysis / inquiry_handling_record"]
    end

    subgraph External["External"]
        Groq["Groq API - openai/gpt-oss-120b"]
    end

    Services -->|JPA / Hibernate| Data
    Services -->|"HTTP POST /chat/stream (JSON, order/product snapshots)"| Route
    Route -.->|"text/event-stream: status/delta/intent/done/error"| Services
    Services -.->|"text/event-stream relayed to browser"| Customer
    GroqClient -->|HTTPS| Groq
    Groq -.->|streamed tokens| GroqClient
```

**Important boundary:** the Python AI service never opens a connection to the business database. Order and product information is supplied by Spring Boot inside the request as untrusted display snapshots; the model uses it only to compose the reply.

## 2. Responsibilities

| Component | Responsibility |
|---|---|
| Frontend (Vue 2.7) | Customer chat page, agent console, SSE parsing with `fetch + ReadableStream`, safe Markdown rendering, 5-second history polling for human replies. |
| Backend (Spring Boot, Java 17) | Business API; owns all business data; chat session/message state; SSE relay; human handoff orchestration; validation and error-code mapping. |
| AI service (Python 3.12, FastAPI) | Intent analysis, Groq SDK calls, multi-turn prompt construction, streaming reply generation. No database access. |
| Database (MySQL 8) | Business tables, three-table inquiry model, and two-table chat model. |

## 3. API Call Flow

Spring Boot exposes the chat API under `/api/chat/sessions` (verified from `ChatController.java`):

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/chat/sessions` | Create a session (email, title, optional order link) |
| `GET` | `/api/chat/sessions?customer_email=...` | List a customer's sessions |
| `GET` | `/api/chat/sessions/agent?status=WAITING_HUMAN` | Agent queue, waiting sessions first |
| `GET` | `/api/chat/sessions/{id}` and `/{id}/messages` | Detail and history |
| `PATCH` | `/api/chat/sessions/{id}/order` | Link or unlink an order |
| `POST` | `/api/chat/sessions/{id}/messages` | Persist a message without an AI call |
| `POST` | `/api/chat/sessions/{id}/messages/stream` | **SSE** — stream a real Groq reply |
| `POST` | `/api/chat/sessions/{id}/messages/retry` | **SSE** — retry the last failed AI reply |
| `POST` | `/api/chat/sessions/{id}/handoff` | Move to `WAITING_HUMAN` |
| `POST` | `/api/chat/sessions/{id}/human-messages` | Agent reply (only in `WAITING_HUMAN`) |
| `POST` | `/api/chat/sessions/{id}/resolve` | `WAITING_HUMAN -> RESOLVED` (idempotent) |
| `POST` | `/api/chat/sessions/{id}/resume-ai` | `WAITING_HUMAN` / `RESOLVED -> ACTIVE` |

The Python service exposes `POST /chat/stream` for Spring Boot's internal use, plus `POST /analyze-inquiry` and `GET /health`.

Vue talks to Spring Boot only; it never calls the Python service directly. In development, `/api` is proxied from port 8082 to port 8081.

## 4. SSE Message Flow

```mermaid
sequenceDiagram
    participant U as Customer browser
    participant V as Vue (fetch + ReadableStream)
    participant J as Spring Boot SSE relay
    participant P as Python FastAPI
    participant G as Groq API

    U->>V: Send message
    V->>J: POST /api/chat/sessions/{id}/messages/stream
    J->>J: Persist CUSTOMER message
    J->>P: POST /chat/stream (history + order/product snapshots)
    P->>G: stream=True request
    G-->>P: tokens
    P-->>J: SSE: status -> delta* -> intent -> done
    J-->>V: SSE events relayed unchanged
    V-->>U: Append each delta to the visible reply
    J->>J: Persist AI message on completion
```

The event contract (verified in both Java and Vue code):

| Event | Data | Meaning |
|---|---|---|
| `status` | `{"status":"thinking"}` / `{"status":"waiting_human"}` | Processing state |
| `delta` | `{"content":"..."}` | One text chunk, appended by the browser |
| `intent` | category, priority, analysis source | Snapshot of this turn's intent |
| `done` | message id, analysis status | Completion |
| `error` | safe error code and message | Failure, no stack trace |

Failure handling: a safe code is returned, no stack trace is exposed, and no AI reply is fabricated. Retry reuses the last customer message instead of inserting a duplicate. A `streamSeq` counter and `AbortController` prevent an older stream from overwriting a newer one.

The Java-to-Python HTTP client is fixed to HTTP/1.1, because the JDK's default h2c upgrade is rejected by uvicorn. Java read timeout (20s) is longer than the Python LLM timeout (15s) so Java never times out first.

## 5. LLM Call Flow

1. Spring Boot builds a chat request containing the stored conversation history plus order/product snapshots taken from the business services.
2. Python builds a prompt from those messages and calls the Groq SDK with `model=openai/gpt-oss-120b` (the default in `app/infrastructure/llm/config.py`, overridable by `GROQ_MODEL`).
3. The SDK streams tokens; Python wraps them as `delta` SSE events.
4. On timeout, invalid key, SDK error, invalid JSON, illegal category or out-of-range confidence, the service returns a safe error code. For the one-shot analysis endpoint it falls back to deterministic keyword rules; for chat it returns an error event and never invents a reply.

## 6. Human Handoff Flow

```mermaid
stateDiagram-v2
    [*] --> ACTIVE
    ACTIVE --> WAITING_HUMAN: handoff (explicit action)
    WAITING_HUMAN --> ACTIVE: resume-ai
    WAITING_HUMAN --> RESOLVED: resolve (idempotent)
    RESOLVED --> ACTIVE: resume-ai
    WAITING_HUMAN --> WAITING_HUMAN: agent human-messages
```

- Handoff writes a SYSTEM message and an `ASSIGN` handling record. After handoff, a customer message produces only `status=waiting_human`; no AI call is made and no AI message is added.
- An agent sees waiting sessions through `GET /api/chat/sessions/agent?status=WAITING_HUMAN`, replies through `/human-messages`, then resolves or resumes AI.
- `CLOSED` exists in the model but has no API to set it.
- Handoff requires an explicit user action. Typing "I want a human" in chat does **not** automatically change the session state.

## 7. MySQL Persistence

The current `schema.sql` creates **15 tables**. It already folds in migrations V2–V12. The locally upgraded demo database reports 17 tables after V12 because it carries two legacy tables from earlier iterations; the difference is historical, not missing schema. See `docs/DATABASE_SCHEMA_AND_MIGRATIONS.md` in the backend repository.

| Table group | Tables | Role |
|---|---|---|
| Business core | `customers`, `products`, `orders`, `order_items`, `refund_requests`, `refund_return_items`, `stock_movements`, `shipments`, `shipment_items`, `shipment_events` | Orders, inventory ledger, refunds and logistics |
| Inquiry model | `inquiries`, `inquiry_analysis`, `inquiry_handling_record` | Current inquiry state plus append-only analysis and handling history |
| Chat model | `chat_sessions`, `chat_messages` | Chat sessions and ordered messages |

Key relationships:

- `chat_messages.sequence` is unique per `(session_id, sequence)`, which preserves order and prevents duplicates.
- Senders are `CUSTOMER`, `AI`, `HUMAN` or `SYSTEM`; message types include `TEXT`, `INTENT`, `STATUS` and `ERROR`.
- Chat sessions link to inquiries through logical IDs (`inquiry_id`, `analysis_id`), not physical foreign keys, so chat data has an independent lifecycle.
- The inquiry analysis version is `max(version) + 1`; row locks and version guards stop an older, out-of-order result from overwriting a newer one.

Migrations are applied manually with the MySQL client — there is no Flyway dependency in the project.

---

*Verified against: `ChatController.java`, `ChatStreamService.java`, `routes.py`, `llm/config.py`, Vue `router/index.js` and `api/chat.js`, backend `docs/ARCHITECTURE.md` and `docs/DATABASE_SCHEMA_AND_MIGRATIONS.md`.*
