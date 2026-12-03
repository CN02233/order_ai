# AI-Ready Customer Inquiry & Order Automation System

The system is delivered as **two independent GitHub repositories** — a backend repo and a frontend
repo. Clone and run them separately; neither is a subdirectory of the other.

- **Backend (this repository)** — `https://github.com/CN02233/order_ai.git`. It contains two
  applications:
  - `python-api/` — FastAPI inquiry-analysis and real-time AI-chat service. It calls Groq for
    classification and streaming replies, falls back to deterministic rules for analysis, and never
    owns or reads business data directly.
  - `springboot-api/` — Spring Boot business API plus the AI-chat orchestration layer (sessions,
    messages, SSE relay, human handoff). It owns all business data in MySQL.
- **Frontend (separate repository)** — `https://github.com/CN02233/vue_workbench.git`. It contains
  the Vue 2 customer support workbench at the repository root, including the customer AI-chat page
  (`/#/customer-inquiry`) and the agent handoff console (`/#/agent-chat`). There is no
  `vue-workbench/` directory inside this backend repository.

Business rules are deterministic; refund requests are created for human review and never execute
refunds automatically. The customer inquiry module is a Groq-driven multi-turn AI conversation with
SSE streaming; the agent can take over a session and hand it back to the AI.

## Portfolio

A curated English project portfolio is in [`portfolio/README.md`](portfolio/README.md). It gives a
non-technical overview of the problem, solution, architecture, features, validation evidence,
technical decisions and known limitations. It is documentation only and contains no business code.

## Clone the two repositories

```sh
# 1) Backend: Python AI service + Spring Boot business API
git clone https://github.com/CN02233/order_ai.git
cd order_ai

# 2) Frontend: Vue 2 workbench (a separate repo, cloned next to the backend)
cd ..
git clone https://github.com/CN02233/vue_workbench.git
```

Set up and start each application following sections 1–3 below. The order is: create the MySQL
database and apply migrations (section 2), start the Python API (section 1), start Spring Boot
(section 2), then start the Vue workbench (section 3).

## Business model

Inventory, orders and refunds are one closed loop, not three CRUD screens:

- **Order is the core.** An order reserves stock when it is created and releases it when it is cancelled.
- **Inventory supports fulfilment.** Every stock change goes through `InventoryService`, which locks the
  product row, refuses negative stock and appends a row to `stock_movements` in the same transaction.
  No controller writes `products.stock` directly.
- **Refund hangs off an order.** One order can have several refund requests, but the sum of pending and
  approved requests never exceeds the order total. Approval only records a human decision — no money
  moves. Stock increases only when returned goods are physically accepted, and only for the accepted
  quantity. Only `PROCESSING`, `SHIPPED` and `DELIVERED` orders accept a refund request: a cancelled
  order never had goods to send back.
- **Logistics fulfils the order.** A parcel (`shipments`) carries explicit lines of an order
  (`shipment_items`) and has its own tracking timeline (`shipment_events`). One order can ship in
  several parcels; the units across non-cancelled parcels can never exceed the ordered quantity.
  Shipping does not touch stock again — checkout already reserved it. A parcel can only be created for
  an order that is still `PROCESSING`, i.e. one that still has units in the warehouse.
- **Inventory rows are never deleted out from under history.** A product referenced by any order line
  is refused (409) and its row carries `order_count`, so the workbench greys the delete button out.
  Products with stock movements are refused for the same reason: the ledger has to stay explainable.

Order status moves forward only: `PROCESSING → SHIPPED → DELIVERED`, with `CANCELLED` allowed from
`PROCESSING` only (and never while a refund request is open or approved, or while a parcel is in
flight). The order turns `SHIPPED` only once **every** unit is on a parcel, so a partially shipped
order stays `PROCESSING` and keeps accepting the next parcel; it becomes `DELIVERED` when every parcel
is delivered. Deleting the last parcel rolls a shipped order back to `PROCESSING`.

## 1. Configure and start the Python API

Open `python-api/` as a PyCharm project. Use its existing `.venv/bin/python` interpreter and the **Order AI API** run configuration. Its working directory must be `python-api/`. Debug mode intentionally runs without Uvicorn `--reload` so breakpoints attach to the request-serving process; restart the service after Python edits. The API loads `python-api/.env` automatically; copy `.env.example` to `.env` and set the MySQL URL there. The database itself must already exist. Without `.env`, local development falls back to SQLite at `python-api/data/app.db`.

Alternative terminal commands from the repository root:

```sh
cd python-api
.venv/bin/uvicorn app.main:app --reload --host 127.0.0.1 --port 8000
```

Business demo data remains in MySQL and is managed by Java. Python API docs: `http://127.0.0.1:8000/docs`.

## 2. Start Spring Boot

Spring Boot connects to the same MySQL database (`order_ai`) as the Python setup and reads connection details and the Python service address from the active `local` profile in `springboot-api/src/main/resources/application-local.yml`. That file holds real credentials and is gitignored — it is never committed. To create your own, copy the committed template `springboot-api/src/main/resources/application-local.example.yml` to `application-local.yml` and replace the `CHANGE_ME` placeholders with your local MySQL settings. The base `application.yml` activates the `local` profile, so no command-line or IDE environment variables are required. Edit the profile YAML to change these values.

For an existing database, apply the migrations in `springboot-api/src/main/resources/db/migration/`
in version order (V2 → V12), each exactly once. There is no Flyway dependency; run them with the
MySQL client. The complete list, purpose and execution history are archived in
`docs/DATABASE_SCHEMA_AND_MIGRATIONS.md`.

- **V2–V5** — legacy key widening, order/inventory/refund lifecycle, stock ledger, review audit,
  shipment tracking and backfill (see the archive for per-file detail).
- **V6–V8** — persist the full inquiry analysis result, separate `ai_category`, and the three-table
  consultation model (`inquiries` current state + append-only `inquiry_analysis` /
  `inquiry_handling_record`).
- **V9** — allow `MANUAL_UPDATE` in the handling-record action CHECK (single atomic `ALTER TABLE`).
- **V10** — nullable `inquiries.order_id` / `order_number` (optional order link, T8-1).
- **V11** — relax four inquiry create fields to nullable (create-before-analysis contract).
- **V12** — create `chat_sessions` / `chat_messages` and their indexes (T9 AI chat).

New databases should use the full schema in `springboot-api/src/main/resources/schema.sql`, which
already reflects V2–V12.

```sh
cd springboot-api
mvn spring-boot:run
```

The proxy listens on port 8081 and forwards requests to the Python API at port 8000. Override with `BUSINESS_API_URL` if needed.

## 3. Start Vue 2 workbench (separate repository)

The frontend lives in its own repo cloned alongside this one, not under `order_ai/`:

```sh
cd ../vue_workbench
npm install
npm run serve       # http://localhost:8082
npm run format      # prettier --write, 100 columns, single quotes, no semicolons
```

Front-end style is enforced by Prettier (`.prettierrc.json`): 100-column lines, two-space indent,
single quotes, no semicolons, one attribute per line when a tag no longer fits. Run `npm run format`
before committing; `npm run format:check` only verifies.

Open `http://localhost:8082`. Vue sends `/api` requests through the dev proxy to Spring Boot (default `http://localhost:8081`; override with `BUSINESS_API_URL` when testing another instance). The workbench renders create/edit as modal dialogs: customer, product and order references are chosen from dropdowns, stock changes go through the dedicated adjustment endpoint, refund return lines are picked from the selected order's items, and a shipment is created by choosing an order and confirming how many units of each line go into the parcel.

## Database migrations

`springboot-api/src/main/resources/schema.sql` is the full schema for a brand-new database (V2–V12
already folded in). An existing database is upgraded by applying the files in
`src/main/resources/db/migration/` in version order (`V2` … `V12`), each once; there is no Flyway
dependency, so run them with the MySQL client. `V5` backfills one parcel per order that already
carried a free-text tracking number; `V12` creates the AI-chat tables. The authoritative, annotated
copy of every DDL/CUD statement and its execution history is archived in
`docs/DATABASE_SCHEMA_AND_MIGRATIONS.md`.

## Run backend tests

```sh
cd springboot-api
mvn test
```

The tests run against in-memory H2 with `ddl-auto: create-drop` (`src/test/resources/application-test.yml`) and cover stock reservation, insufficient-stock rollback, cancellation release, the status machine, order deletion (stock release, child cascade, open-refund guard), cumulative refund limits, the refundable-order whitelist, manual review, partial goods receipt, idempotency, the whole logistics flow (full/partial shipment, processing-only parcel creation, over-shipment refusal, forward-only parcel status, order delivery roll-up, parcel deletion rollback, cascade delete), and customer deletion (allowed only while the customer owns no order).

## Run frontend tests

The workbench carries two layers, both in the separate frontend repository. They complement the
backend suites: the Jest run proves the browser refuses illegal options before a request is ever
sent, and the Playwright run proves the rendered page actually behaves that way.

```sh
cd ../vue_workbench
npm install

npm run test:unit                     # Jest + Vue Test Utils, no backend required
PW_CHANNEL=chrome npm run test:e2e    # Playwright, needs the API on 8081
```

`test:unit` mounts `App.vue` with a stubbed HTTP client and covers what the UI must not allow: the
logistics order dropdown offers only `PROCESSING`, the refund dropdown offers
`PROCESSING/SHIPPED/DELIVERED` and never `CANCELLED`, editing keeps the record's current order
visible, the parcel status machine never moves backwards, shipment quantities prefill with the
remaining units, an inventory row linked to orders keeps its delete button disabled, and every column
header resolves to a translation instead of a raw field name.

`test:e2e` drives a real browser. It starts the dev server on 8082 itself, reuses two fixture products
and resets their stock, seeds one customer plus three orders (processing, fully shipped, cancelled),
asserts the dropdown options and prefilled quantities, then deletes the parcels, orders and customer
it created. The fixture products stay because their stock movements are append-only and a product with
movements cannot be deleted by design; they are reused rather than recreated, so the catalogue does
not grow. Options:

```sh
PW_CHANNEL=chrome npx playwright test --headed   # watch the clicks
PW_CHANNEL=chrome npx playwright test -g "库存"   # one test only
PW_CHANNEL=chrome npx playwright test --ui       # step through, time-travel debugging
BUSINESS_API_URL=http://127.0.0.1:8091 PW_CHANNEL=chrome npm run test:e2e   # other instance
```

`PW_CHANNEL=chrome` reuses an installed Chrome instead of Playwright's bundled build; drop it once
`npx playwright install chromium` has run (required in CI). Failures leave a trace under
`test-results/`, replayable with `npx playwright show-trace test-results/<case>/trace.zip`.

## Run the smoke test

The H2 tests prove the rules but never touch a real database, so they cannot catch a broken migration,
a missing foreign key or a transaction that silently commits. `smoke/smoke_test.py` drives a **running**
API over HTTP and walks the whole loop: checkout reserves stock, cancellation releases it, refund amounts
are capped, review is one-shot, returned goods restock only on receipt, parcels move forward only, and
deleting records respects the audit rules.

```sh
# with the API already running on 8081
python3 smoke/smoke_test.py

# against another instance
python3 smoke/smoke_test.py --base-url http://127.0.0.1:8091
SMOKE_BASE_URL=http://127.0.0.1:8091 python3 smoke/smoke_test.py
```

It needs nothing but Python 3 — no third-party packages. Exit code is `0` when every check passes and `1`
otherwise, so it can gate a deploy. `--keep` skips the cleanup pass if you want to inspect the data.

Two things survive each run **on purpose**, and the script asserts that they do, because they are the
business rules: an approved refund is retained for audit (its order cannot be deleted) and a product with
stock movements keeps its ledger (it cannot be deleted). Purge the remains of earlier runs on a
development database with:

```sh
mysql -h127.0.0.1 -uroot -p order_ai < smoke/cleanup.sql
```

That script deletes by name prefix (`ORD-SMOKE-*`, `SMOKE-*`, `smoke+*@example.com`), so only point it at
a database whose contents you can identify.

## Run Python tests

```sh
cd python-api
.venv/bin/python -m pytest -q
```

## Python inquiry analysis: LLM first, rules as fallback

`POST /analyze-inquiry` now asks Groq to classify the inquiry first. A missing key,
timeout, SDK error, invalid JSON, illegal category or out-of-range confidence is
treated as an AI failure and transparently falls back to the unchanged keyword
classifier in `app/domain/classifier.py`. The response always has the same shape:

```json
{
  "category": "ORDER_QUERY",
  "confidence": 0.95,
  "needs_human_review": false,
  "suggested_reply": "You can track your order using the tracking link.",
  "analysis_source": "AI",
  "error_message": null
}
```

`analysis_source` is `AI` or `RULE_BASED`; on fallback `suggested_reply` is `null`
and `error_message` holds a short, safe reason. Only `REFUND`, `COMPLAINT` and
`OTHER` require human review — one shared rule covers both paths. `confidence`
is the model's **self-assessment**, not a calibrated probability; the rule path
uses 1.0 for a keyword match and 0.5 for `OTHER`.

Configure in `python-api/.env` (copy from `.env.example`) or as real environment
variables; the key is never read from code or written to logs:

```env
GROQ_API_KEY=
GROQ_MODEL=openai/gpt-oss-120b
LLM_TIMEOUT_SECONDS=15
```

The model is `openai/gpt-oss-120b` everywhere: this documented example, `.env.example` and the code
defaults. If a stale local `.env` pins any other model, reset it to `openai/gpt-oss-120b`.

Without `GROQ_API_KEY` the service runs deterministically on rules, so no key is
needed for local development or tests. Service logs record request id, AI
outcome, source, category, duration and fallback reason; they never contain the
customer email, inquiry text, API key or a raw model response. The Spring Boot
DTO ignores the two additive JSON fields, so no Java or Vue change is required.

All LLM tests mock the client and run without a real key:

```sh
cd python-api
.venv/bin/python -m pytest -q
```

## Real-time AI customer service (T9)

The customer page (`/#/customer-inquiry`) is a Groq-driven multi-turn chat, not a one-shot form.
The customer enters an email (the only identity on that page); orders for that email are loaded
automatically and can optionally be linked to a session. Spring Boot owns the session/message state
in `chat_sessions` / `chat_messages` and relays the Python SSE stream to the browser; the Python API
never opens the business database — Java passes order/product snapshots as untrusted context.

Session status moves `ACTIVE → WAITING_HUMAN → RESOLVED → ACTIVE`:
a customer or agent can request human handoff (AI replies stop), an agent replies from
`/#/agent-chat`, marks the session resolved, or resumes AI. Reaching `RESOLVED` is idempotent;
`CLOSED` is reserved and has no API to set it. The customer UI polls message history every 5s to
pick up human replies without WebSocket (explicitly out of scope).

SSE events emitted on `POST /api/chat/sessions/{id}/messages/stream` (and `/messages/retry`):
`status`, `delta`, `intent`, `done`, `error`. Failures return a safe error code, never a stack
trace, and never fabricate an AI reply; retry reuses the last customer message without inserting a
duplicate. Configure the model in `python-api/.env` (`GROQ_MODEL=openai/gpt-oss-120b`); the Java
read timeout (20s) is longer than the Python LLM timeout (15s) so Java never times out first.

Full requirement-to-implementation trace and acceptance evidence are in `docs/REQUIREMENTS.md` and
the `outputs/T9_*.md` reports (final acceptance: `outputs/T9_final_acceptance_report.md`); the
environment/Groq/migration/architecture notes live in `docs/ARCHITECTURE.md`. The `outputs/` reports
live at the workspace root, one level above this repository, and are archived separately from both
git repositories.

## Main API endpoints

Management APIs are paginated and filterable; all responses use the `{status, message, data, timestamp}` envelope.

- `POST /inquiries` classify and persist an inquiry (requires `Idempotency-Key`)
- `GET /api/customers?limit=200` — customer dropdown for order forms
- `GET /customers/by-email/{email}` and `/customers/by-email/{email}/orders`
- `DELETE /api/customers/{id}` — remove a customer that never ordered; refused (409) while any order still belongs to it, because the order keeps its customer for history
- `GET /api/orders`, `POST /api/orders` — list/create; create reserves stock and snapshots prices
- `GET /api/orders/{order_number}` — items (with `shipped_quantity`), shipments, refunds, pending/refunded/refundable amounts
- `PUT /api/orders/{order_number}` — advance status or cancel
- `DELETE /api/orders/{order_number}` — hard-delete an order and its children (parcels, refunds, items); refused (409) while a pending/approved refund is open, otherwise releases any still-reserved stock first. The stock ledger is kept for audit.
- `GET /api/orders/{order_number}/shipments` — parcels of one order
- `GET /api/shipments` — list parcels; filters `order_number`, `tracking_number`, `carrier`, `status`, `created_from`, `created_to`
- `POST /api/shipments` — create a parcel, `{order_number, carrier, tracking_number, estimated_delivery, receiver_name, note, items}`; `order_number` must still be `PROCESSING`, and omitting `items` ships every unshipped unit. The order turns `SHIPPED` once nothing is left in the warehouse.
- `GET /api/shipments/{id}` — parcel with its order lines and tracking timeline
- `PUT /api/shipments/{id}` — carrier/tracking correction, or a forward-only status change (`CREATED → PICKED_UP → IN_TRANSIT → DELIVERED`, `EXCEPTION`, `CANCELLED`); `location`/`description` are stored on the event it creates
- `POST /api/shipments/{id}/events` — append one tracking scan, optionally with a status
- `DELETE /api/shipments/{id}` — remove a parcel that has not been picked up; deleting the last one rolls the order back to `PROCESSING`
- `GET /api/products`, `POST /api/products` — catalogue; the create payload is the opening balance, and each list row carries `order_count` (order lines pointing at the product) so the UI knows the row is not deletable
- `PUT /api/products/{sku}` — catalogue edit only; a stock change here is rejected
- `DELETE /api/products/{sku}` — refused (409) while any order line references the product or when it has stock movements
- `GET /api/products/{sku}/orders` — orders that bought this product
- `GET /api/products/{sku}/stock-movements` — append-only stock ledger
- `POST /api/products/{sku}/stock-adjustments` — manual correction, `{delta, note}`, reason required
- `GET /api/refund-requests`, `POST /api/refund-requests` — list/create (requires `Idempotency-Key`)
- `GET /api/refund-requests/{id}` — refund with order summary and return lines
- `POST /api/refund-requests/{id}/approve` / `reject` — manual decision only
- `POST /api/refund-requests/{id}/receive` — accept returned goods; only accepted quantities re-enter stock
- `GET /api/health`

AI chat (see `docs/ARCHITECTURE.md` for request/response schemas):

- `POST /api/chat/sessions` — create a session (`customer_email`, `title`, optional `order_id`)
- `GET /api/chat/sessions?customer_email=…` — a customer's own sessions
- `GET /api/chat/sessions/agent?status=WAITING_HUMAN` — agent queue, waiting sessions first
- `GET /api/chat/sessions/{id}`, `GET /api/chat/sessions/{id}/messages` — detail and history
- `PATCH /api/chat/sessions/{id}/order` — link/unlink an order
- `POST /api/chat/sessions/{id}/messages` — persist a message without an AI call
- `POST /api/chat/sessions/{id}/messages/stream` — **SSE**: stream a real Groq reply
- `POST /api/chat/sessions/{id}/messages/retry` — **SSE**: retry the last failed AI reply
- `POST /api/chat/sessions/{id}/handoff` — move to `WAITING_HUMAN` (AI stops)
- `POST /api/chat/sessions/{id}/human-messages` — agent reply (only while `WAITING_HUMAN`)
- `POST /api/chat/sessions/{id}/resolve` — `WAITING_HUMAN → RESOLVED` (idempotent)
- `POST /api/chat/sessions/{id}/resume-ai` — `WAITING_HUMAN`/`RESOLVED → ACTIVE`
- Python internal: `POST /chat/stream` — Groq streaming, consumed by Java only

## Example requests

All request/response bodies below are the `data` part of the standard envelope.

Create an order (`customer_id` is the numeric customer id, not an email; each line uses `sku` + `quantity`):

```sh
curl -X POST http://127.0.0.1:8081/api/orders \
  -H 'Content-Type: application/json' \
  -d '{"order_number":"ORD-DEMO-1","customer_id":1,"items":[{"sku":"MUG-001","quantity":2}]}'
```

Create a refund request (`Idempotency-Key` is required; `return_items` is only for `RETURN_AND_REFUND`,
and `order_item_id` comes from the order detail's `items[].id`):

```sh
curl -X POST http://127.0.0.1:8081/api/refund-requests \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: refund-demo-1' \
  -d '{"order_number":"ORD-DEMO-1","reason":"arrived damaged","amount":12.99,"refund_type":"RETURN_AND_REFUND","return_items":[{"order_item_id":11,"quantity":1}]}'
```

Ship a full order (`items` omitted) or a partial one (`order_item_id` comes from the order detail's
`items[].id`; the sum per line may not exceed `quantity - shipped_quantity`):

```sh
curl -X POST http://127.0.0.1:8081/api/shipments \
  -H 'Content-Type: application/json' \
  -d '{"order_number":"ORD-DEMO-1","carrier":"SF Express","tracking_number":"SF1234567890","estimated_delivery":"2026-11-20","items":[{"order_item_id":11,"quantity":1}]}'
```

Then move it along (each call appends a tracking event):

```sh
curl -X PUT http://127.0.0.1:8081/api/shipments/1 \
  -H 'Content-Type: application/json' \
  -d '{"status":"DELIVERED","location":"Hangzhou","description":"Signed by customer"}'
```

Paginated lists (`GET /api/orders`, `/api/products`, `/api/refund-requests`, `/api/shipments`) return a stable DTO:
`data.content` is the page of rows and `data.page` holds `size`, `number`, `totalElements` and `totalPages`.

