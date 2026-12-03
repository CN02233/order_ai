# Limitations

This section states the current version's boundaries honestly. It is written for clients who want to know what is built and what is not.

## 1. Browser E2E does not cover the full AI chat flow

The Playwright suite has 4 browser tests covering logistics, refund and inventory dropdown behaviour. It does **not** drive `#/customer-inquiry` or `#/agent-chat` end to end — no automated browser test clicks through the SSE stream, Groq reply, human handoff, human reply or resolve/resume flow. A complete browser-level test for AI chat and human takeover is still to be written.

## 2. AI chat validation is not the same as browser E2E

The T9 validation used real HTTP/API calls with real Groq and MySQL, plus the Vue dev-server proxy and observed SSE output. The SSE parser is covered by Jest unit tests with mocked streams. These are strong signals, but they are not equivalent to a full browser click-through. The two kinds of validation are reported separately in [TESTING_AND_VALIDATION.md](TESTING_AND_VALIDATION.md).

## 3. This is a runnable demo, not a deployed commercial SaaS

The project runs locally (Spring Boot on 8081, Python on 8000, Vue on 8082). It has not been presented as a hosted, production-deployed product with customers, billing or an SLA. No such claims are made here.

## 4. Groq calls depend on a valid key and network egress

Real AI replies require a valid Groq API key and reachable network access to `api.groq.com`. In the validation environment, direct access and the standard proxy returned 403; only a specific local proxy worked, and the Groq SDK did not read the environment proxy automatically. Without a valid key, the one-shot analysis path falls back to deterministic rules, but chat streaming needs the key. Production deployment must decide the network egress or SDK proxy configuration.

## 5. Handoff requires an explicit action

The session enters `WAITING_HUMAN` only when the user clicks the existing handoff action (backend `POST /api/chat/sessions/{id}/handoff`). Typing "I want to speak to a human" in the chat produces an AI text reply about transferring, but it does **not** automatically change the session state. Automatic text-triggered handoff is not implemented.

## 6. Refunds are advisory and application-only

The AI explains the refund process and can feed the existing application flow, but it never executes a refund. Refund requests are created through the business API and require human review. This is a deliberate safety boundary, not an unfinished feature.

## 7. `CLOSED` session status is reserved but unreachable

The chat session model includes a `CLOSED` status, but no API sets it. The reachable states are `ACTIVE`, `WAITING_HUMAN` and `RESOLVED`.

## 8. Local database migrations are manual

There is no Flyway dependency and no Flyway history table. Migrations V2–V12 are SQL files applied manually with the MySQL client, each once. A fresh database uses `schema.sql` directly; the locally upgraded demo database has a different table count because of historical tables. A production migration strategy (continue manual SQL or introduce a Flyway baseline) is a decision for deployment.

## 9. Customer identity on the customer page is an email address

The customer chat page identifies a customer by email and loads that email's orders. It is not a full authentication system; no customer login flow was verified in the chat path.

## 10. Two real defects were found and fixed during validation

For transparency: real end-to-end testing uncovered that a wrong context key silently dropped real order data, and that the JDK HTTP client's default protocol upgrade was rejected by the Python server. Both were fixed and covered by regression tests. They are listed here so the validation story is complete, not hidden.

---

*Sources: current code in both repositories and `outputs/T9_final_acceptance_report.md`. Reviewed 2026-12-03.*
