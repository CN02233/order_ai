# Features

Each feature below describes what it does, how it works in the current code, and the business value it provides.

## 1. Order Query

**What it does.** Answers questions such as "Where is my order?" with the customer's real order status and tracking number.

**How it works.** When the customer enters an email, the frontend loads that email's orders and can link one to the chat session. Spring Boot reads the order from its business service and passes a display snapshot to the Python service inside the chat request. The AI classifies the intent as `ORDER_QUERY` and generates a natural-language reply using those fields.

**Business value.** Customers get an immediate, specific answer ("order ORD-10001 shipped, tracking TRACK-ABC1233") instead of a generic policy statement, without an agent opening the admin panel.

## 2. Product Inventory Query

**What it does.** Answers stock questions using the current catalogue quantity.

**How it works.** A product snapshot is passed to the AI service in the same way as order data. In real validation, the assistant first asked which product was meant, then answered "24 units available" for `MUG-001`, matching the API value.

**Business value.** Stock questions are answered from real data; the assistant does not invent a number. This avoids the common failure mode of a chatbot confidently stating the wrong stock.

## 3. Refund Inquiry

**What it does.** Explains the refund process and asks for the information needed to start a request.

**How it works.** The intent is classified as `REFUND` with a saved priority. The AI describes the existing process and requests order details. In real validation, the number of refund requests stayed at 1 before and after the conversation — **no refund was created or executed**.

**Business value.** Customers understand the next step immediately; the business keeps full human control over money. See the boundary note below.

> **Refund boundary:** refund inquiry and refund execution are strictly separate. The AI only explains the process and can feed the existing application flow. Actual refund requests are created through the business API with a human review step. The AI never executes a refund.

## 4. AI Multi-turn Conversation

**What it does.** Keeps context across several messages in one session.

**How it works.** Every chat request carries the stored message history for that session. In real validation, the customer asked "Can you remind me what I said first?" and the assistant correctly repeated the first message.

**Business value.** Customers do not repeat themselves; the conversation feels continuous and support agents can review the full history later.

## 5. SSE Streaming Response

**What it does.** Displays the AI reply in real time, as the response is generated.

**How it works.** Spring Boot exposes `POST /api/chat/sessions/{id}/messages/stream` with `text/event-stream`. Events are `status`, `delta`, `intent`, `done` and `error`. The Vue client parses the stream with `fetch + ReadableStream` and appends each `delta` to the visible reply.

**Business value.** The customer sees progress immediately rather than waiting for a long blocking response. A failed stream returns a safe error code, never a stack trace and never a fabricated reply.

## 6. Chat Session Persistence

**What it does.** Stores sessions and messages so a conversation survives a page refresh or a later visit.

**How it works.** `chat_sessions` and `chat_messages` in MySQL hold the session state and ordered messages. Message sequence numbers are unique per session. In real validation, refreshing the page returned the same message IDs in the same order.

**Business value.** No conversation is lost when the browser reloads, and the history is available for human agents and review.

## 7. Human Handoff

**What it does.** Moves a session from AI control to a human agent.

**How it works.** An explicit handoff action calls `POST /api/chat/sessions/{id}/handoff`, setting the session to `WAITING_HUMAN`. A SYSTEM message and an `ASSIGN` handling record are written. After that, customer messages produce only `status=waiting_human`; no AI reply is generated.

**Business value.** Cases the AI cannot resolve reach a person, and the AI cannot interfere while the agent is working.

## 8. Agent Reply

**What it does.** Lets an agent answer a waiting session.

**How it works.** The agent console (`#/agent-chat`) lists sessions with `WAITING_HUMAN` first. `POST /api/chat/sessions/{id}/human-messages` stores a `HUMAN` message; the customer receives it through the history poll.

**Business value.** One queue gives agents the sessions that need attention, and the customer continues in the same conversation.

## 9. Resolve Session

**What it does.** Marks a handled session as resolved.

**How it works.** `POST /api/chat/sessions/{id}/resolve` moves `WAITING_HUMAN -> RESOLVED`. Calling it twice is idempotent. Active or closed sessions return 409.

**Business value.** Agents can close the loop on a case without deleting the conversation history.

## 10. Resume AI Conversation

**What it does.** Gives a resolved or waiting session back to the AI.

**How it works.** `POST /api/chat/sessions/{id}/resume-ai` moves `WAITING_HUMAN` or `RESOLVED` back to `ACTIVE`, after which AI replies resume.

**Business value.** The business can return routine follow-ups to automation once a human has handled the exception, without starting a new session.

---

*Feature behaviour verified against the current backend/frontend code and the five real business scenarios in `outputs/T9_final_acceptance_report.md`.*
