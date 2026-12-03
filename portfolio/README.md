# AI-Powered Customer Support & Order Automation System

**A working demo that connects an AI chat assistant to real order, inventory and refund APIs — so customers get answer grounded in their own data, and difficult cases reach a human agent.**

---

## What this project solves

Small businesses spend a lot of time answering the same questions: *Where is my order? Is this product in stock? How do I request a refund?* A generic chatbot can repeat a policy, but it cannot see the customer's actual order or stock level.

This system closes that gap. The AI assistant reads real order and product data through the business API before it replies, keeps the conversation across multiple turns, streams the answer as it is generated, and hands the session to a human agent when the customer asks. It is an integration of AI conversation with existing business operations — not a standalone chatbot.

## Main capabilities

- **Order query** — answers "Where is my order?" using the customer's real order status and tracking number.
- **Product inventory query** — answers stock questions from the current catalogue, without inventing numbers.
- **Refund inquiry** — explains the refund process and collects details; it **never executes a refund**.
- **AI multi-turn conversation** — remembers earlier messages in the same session.
- **SSE streaming replies** — the answer appears in real time, as the response is generated.
- **Chat session persistence** — sessions and messages are stored in MySQL; refreshing the page restores the conversation.
- **Human handoff** — an explicit action moves a session to `WAITING_HUMAN` and stops the AI.
- **Agent reply, resolve and resume AI** — the agent answers, marks the session resolved, or gives it back to the AI.

## Technology stack

| Layer | Technology (as in the code) |
|---|---|
| Frontend | Vue 2.7, Vue Router 3, Jest, Playwright |
| Backend | Java 17, Spring Boot, Spring Data JPA / Hibernate |
| AI service | Python 3.12, FastAPI, Groq SDK |
| LLM | `openai/gpt-oss-120b` |
| Database | MySQL 8 |
| Streaming | Server-Sent Events (SSE) |

> Note: the project brief mentioned Java 21, but the current `pom.xml` sets `<java.version>17</java.version>`; the table follows the code.

## Architecture overview

```text
Browser (Vue, port 8082)
   |  /api/*  via dev proxy -> http://localhost:8081
   v
Spring Boot (port 8081)
   |-- Business API: orders / products / refunds / shipments / inquiries / customers
   `-- Chat API: sessions / messages / SSE relay / handoff
        |  HTTP POST {app.ai.base-url}/chat/stream  (JSON request)
        v
Python FastAPI (port 8000)
   `-- POST /chat/stream -> Groq SDK (openai/gpt-oss-120b) -> SSE chunks back
```

Spring Boot owns all business data and passes order/product snapshots to the Python service as untrusted display context. The Python service never connects to the business database. See [ARCHITECTURE.md](ARCHITECTURE.md) for the full flow and Mermaid diagram.

## Demo workflow

1. Open the customer page (`#/customer-inquiry`) and enter an email. Orders for that email load automatically and can be linked to the session.
2. Ask *"Where is my order?"* — the AI replies using real order data, streamed into the page.
3. Ask a follow-up question — the reply uses the earlier conversation context.
4. Click **Handoff** — the session becomes `WAITING_HUMAN` and the AI stops replying.
5. In the agent console (`#/agent-chat`), reply as a human, mark the session **Resolved**, or **Resume AI**.

Refund requests are created for human review through the existing business API. The AI only explains the process.

## Testing summary

| Layer | Result |
|---|---|
| Java (`mvn test`) | 254 passed / 0 failed / 3 skipped |
| Python (`pytest`) | 57 passed |
| Vue (`jest`) | 15 suites / 341 tests passed |
| Vue production build | success |
| Real Groq API + real MySQL 8.0.46 | five business scenarios and six real-API exception cases validated (one further exception case covered by a mocked unit test) |

Real LLM validation and automated Mock tests are reported separately; see [TESTING_AND_VALIDATION.md](TESTING_AND_VALIDATION.md).

## Repository links

- Backend: <https://github.com/CN02233/order_ai>
- Frontend: <https://github.com/CN02233/vue_workbench>

## Project limitations

This is a runnable demonstration system, not a deployed commercial SaaS. The Playwright browser suite does not yet cover the full AI chat and human handoff flow; Groq calls require a valid API key and working network egress; handoff requires an explicit click rather than detecting the phrase "I want a human"; and refunds are advice plus an application flow only. See [LIMITATIONS.md](LIMITATIONS.md) for the complete list.

---

*All technical facts in this portfolio were verified against the current `main` branches of the two repositories and the T9 final acceptance report on 2026-12-03.*
