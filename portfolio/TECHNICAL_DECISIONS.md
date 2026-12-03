# Technical Decisions

Each decision below is tied to what this project actually implements. Where the code does not support a firm conclusion, it is marked **to be confirmed** rather than guessed.

## 1. Why Spring Boot manages business data

Spring Boot is the system of record: orders, products, refunds, shipments and chat sessions live in MySQL behind its business API. All write operations go through business services — for example, stock changes go through `InventoryService`, which locks the product row, refuses negative stock and appends to the stock ledger in the same transaction.

**Rationale in this project.** Business rules (stock reservation, refund limits, forward-only status) need transactions and consistency guarantees. Keeping them in one service with JPA/Hibernate and row locks means the AI layer cannot bypass them. Every AI answer about an order or product is based on data this service already owns.

## 2. Why the Python AI service is separate

Python FastAPI handles intent analysis, Groq calls, multi-turn prompts and streaming; it is a separate application on port 8000.

**Rationale in this project.** The LLM integration depends on the Groq SDK and streaming semantics that fit naturally in Python, while the business rules stay in the transactional Java service. Separating them means an AI-library change does not touch business code, and the AI service can be swapped or scaled independently. The two talk over a simple HTTP contract.

## 3. Why the AI receives data through the business API, not the database

Spring Boot passes order and product snapshots inside the chat request; the Python service has no database connection.

**Rationale in this project.** This keeps a single source of truth for business data and avoids giving the AI layer direct database privileges. It also enforces a clear contract: the AI treats those snapshots as untrusted display context. Real validation showed why this matters — when a context key was wrong (`customer_orders` instead of `orders`), the real order was silently dropped; the fix was made in Java and covered by a regression test.

## 4. Why SSE instead of WebSocket

The reply stream uses Server-Sent Events (`text/event-stream`), not WebSocket.

**Rationale in this project.** The AI reply is one-directional: the server streams tokens to the browser after a normal POST. SSE works over standard HTTP, needs no extra protocol or connection upgrade, and fits the existing proxy setup. Human replies, which need to reach the customer asynchronously, are handled by a 5-second history poll rather than a push channel. WebSocket was explicitly out of scope.

## 5. Why chat messages are persisted

Sessions and messages are stored in `chat_sessions` and `chat_messages`, with a unique `(session_id, sequence)` pair.

**Rationale in this project.** A conversation must survive a page refresh and be reviewable by an agent. Persistence also enables the handoff flow: the agent reads the same history the customer saw. Sequence numbers keep message order stable, and SSE interruption tests confirmed that a complete reply is still stored even if the browser disconnects.

## 6. Why human handoff is needed

An explicit handoff action moves a session to `WAITING_HUMAN` and stops AI replies.

**Rationale in this project.** Refunds, complaints and unusual cases need a person. The handoff is an explicit state change, not a model guess: after handoff, sending a message produces only a `waiting_human` event, so the AI cannot interfere. The agent then replies, resolves or resumes AI — giving automation back only when appropriate.

## 7. Why refunds are not executed by AI

The AI explains the refund process and collects information; only the existing business API with human review creates a refund request.

**Rationale in this project.** A refund moves money. The project's business rules already require a human decision and cap refund amounts against the order total. Letting a language model bypass that would break the audit trail and the financial invariant. In real validation the refund-request count did not change during an AI refund conversation — the boundary is intentional.

## 8. Analysis history and concurrency control

Inquiry analysis uses a version number (`max(version) + 1`), a pessimistic lock on the inquiry row during version allocation, and a version guard at completion. The `begin` and `complete` transactions are short (`REQUIRES_NEW`) and the HTTP call to Python happens outside any open database transaction.

**Rationale in this project.** AI calls are slow. Holding a database transaction across the call would block writers, and letting an older, slower result overwrite a newer one would corrupt the history. The lock-and-guard design prevents both.

## 9. Items that cannot be confirmed from the code

- **Production deployment / hosting model** — not found in the repositories. The system is a local, runnable demo; no deployment configuration for a hosted environment was verified. **To be confirmed.**
- **Authentication and multi-tenant identity** — the customer page uses an email as the only identity; no customer login flow was verified in the chat path. **To be confirmed.**
- **Groq network egress in production** — during validation, direct and proxy access returned 403 in this environment and only a local proxy worked; the SDK did not read the environment proxy. The production network strategy is a deployment decision, not a code decision. **To be confirmed.**

---

*Sources: current `main` branches of both repositories, `docs/ARCHITECTURE.md`, `docs/REQUIREMENTS.md`, and `outputs/T9_final_acceptance_report.md`.*
