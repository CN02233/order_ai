# Testing and Validation

This project uses three distinct kinds of evidence. They are reported separately and must not be confused.

1. **Automated unit and integration tests** — H2 database, fake clients and HTTP mocks. Fast and repeatable, but they do not call the real Groq API.
2. **Real Groq API validation** — real MySQL 8.0.46, a valid API key, and actually running Java/Python services on isolated ports.
3. **Browser-level end-to-end validation** — Playwright tests that click a real browser against a running API.

Automated Mock tests are **not** presented as real LLM tests.

## 1. Automated Unit and Integration Tests

| Layer | Command | Result |
|---|---|---|
| Java | `mvn test` | **254 passed / 0 failed / 3 skipped**, BUILD SUCCESS |
| Python | `.venv/bin/python -m pytest -q` | **57 passed** (one existing Starlette deprecation warning) |
| Vue | `npx jest --runInBand` | **15 suites / 341 tests passed** |
| Vue production build | `npm run build` | success |
| Formatting | `git diff --check` on both repositories | passed |

Test setup: Java tests use H2 in MySQL mode with MockMvc and a local `HttpServer` stub for Python. Python tests mock the Groq client and never use a real key. Vue tests use Jest with Vue Test Utils and stubbed axios/fetch.

The Vue count of **341** was re-run on 2026-12-02 and is the current number. The T9 acceptance report records 338 from the acceptance run; the extra 3 tests are regression cases added afterwards for automatic order loading on the customer page. The updated figure is recorded in the backend `docs/REQUIREMENTS.md` and `docs/ARCHITECTURE.md`.

Coverage highlights include stock reservation and rollback, order status machine, refund limits and human review, shipment lifecycle, inquiry analysis history and concurrency, chat stream parsing (split chunks, CRLF, error events, HTTP errors), retry without duplicate messages, and the agent handoff rules.

## 2. Real Groq API Validation

Environment: MySQL 8.0.46 (`order_ai`), Java and Python services on isolated ports so the developer's running instances were untouched, Vue dev server proxied to the isolated Java instance. A valid Groq key was used; no key value is stored in these documents.

A minimal probe (`POST /chat/stream`) returned `status/delta/intent/done` with the model replying "READY". The model in use was `openai/gpt-oss-120b`.

### Five real business scenarios

| Scenario | Input | Result |
|---|---|---|
| Order query | "Where is my order?" | Passed. Real Groq call, `ORDER_QUERY` intent, real order `ORD-10001 / SHIPPED / TRACK-ABC1233`, multiple SSE deltas, both CUSTOMER and AI messages persisted. |
| Product inventory | "Do you have this product in stock?" then a specific SKU | Passed. The assistant asked which product, then answered "24 units available" for `MUG-001`, matching the API. No invented stock. |
| Multi-turn + recovery | "Hello, I need some help." then a follow-up | Passed. The assistant repeated the first message correctly; after a page refresh, message IDs and order were identical. |
| Refund inquiry | "I want to request a refund." | Passed. `REFUND` intent with `MEDIUM` priority saved; the AI explained the process and asked for details; the refund-request count stayed unchanged. |
| Human handoff | Explicit handoff, agent reply, resolve, resume AI | Passed. Session became `WAITING_HUMAN`, AI stopped, agent saw the queue, HUMAN message persisted and was visible to the customer, `resolve` set `RESOLVED`, `resume-ai` returned to `ACTIVE`. |

### Exception handling — real API validation

Six exception cases were exercised against running services (isolated Java/Python instances and real MySQL, using either a real key or an injected fake key for the failure cases):

| Exception | Result |
|---|---|
| LLM timeout | SSE `error` with a safe message; no stack trace, no fake tokens |
| Invalid API key | SSE `error` with a safe code; the real key was never changed |
| SSE interruption | Customer message persisted; the background job still stored the complete reply |
| Duplicate customer submission | Two distinct customer messages, no hidden duplicate |
| Retry after AI failure | Customer message stayed at one; failed attempts logged; no fabricated success reply |
| Customer message after handoff | Only `waiting_human` status event; no AI call; session state intact |

### Exception handling — automated Mock test

One further case was covered by a mocked unit test, **not** by a real API call:

| Exception | Result |
|---|---|
| Chat history load failure | Vue showed an error without crashing and an empty message list (Jest unit test with a mocked `/messages` rejection) |

Four safety principles held across both groups: customer messages are not lost, not duplicated, AI replies are not fabricated, and session state is not broken.

Two real blocking defects found during this validation were fixed and covered by regression tests: a context key mismatch (`customer_orders` vs `orders`) that silently dropped real order data, and an HTTP/2-to-HTTP/1 issue between the JDK client and uvicorn.

## 3. Browser-Level End-to-End Validation

The Playwright suite in the frontend repository contains **4 tests**. It drives a real browser against a running API and covers:

- the logistics order dropdown offering only `PROCESSING` orders
- shipment quantities prefilled from the remaining units
- the refund order dropdown allowing `PROCESSING/SHIPPED/DELIVERED` and never `CANCELLED`
- the inventory page disabling delete for a product linked to orders

**Scope note.** The Playwright suite does **not** currently drive the AI chat pages (`#/customer-inquiry` and `#/agent-chat`). It does not test the browser-level SSE stream, Groq reply, human handoff, human reply or resolve/resume flow end to end. The T9 AI chat validation above used real HTTP/API calls plus the Vue dev-server proxy and SSE output, and the stream parser is covered by Jest unit tests — it was not a full browser click-through. A complete browser E2E test for the AI chat and human takeover remains to be written.

---

*Sources: `outputs/T9_final_acceptance_report.md`, backend `docs/REQUIREMENTS.md` and `docs/ARCHITECTURE.md`, and the current test suites in both repositories. All figures were checked against actual test runs on 2026-12-02.*
