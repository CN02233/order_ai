"""T9-3 tests for the streaming chat endpoint and multi-turn context."""
import json
import logging

import pytest
from fastapi.testclient import TestClient

from app.api.routes import get_chat_service
from app.infrastructure.llm.errors import REASON_INVALID_JSON, REASON_NOT_CONFIGURED, LlmAnalysisError
from app.main import app


class FakeStreamClient:
    def __init__(self, chunks=None, stream_error=None, complete_answer=None, complete_error=None):
        self.chunks = chunks or []
        self.stream_error = stream_error
        self.complete_answer = complete_answer
        self.complete_error = complete_error
        self.messages = None

    def complete(self, system_prompt, user_prompt):
        if self.complete_error:
            raise self.complete_error
        return self.complete_answer or json.dumps(
            {
                "category": "ORDER_QUERY",
                "priority": "LOW",
                "confidence": 0.9,
                "suggested_reply": "",
            }
        )

    def stream(self, system_prompt, messages):
        self.messages = messages
        if self.stream_error:
            raise self.stream_error
        for chunk in self.chunks:
            yield chunk


@pytest.fixture(autouse=True)
def clear_overrides():
    yield
    app.dependency_overrides.clear()


def client_with(fake):
    from app.services.chat_service import ChatService

    service = ChatService(client=fake)
    app.dependency_overrides[get_chat_service] = lambda: service
    return TestClient(app)


def parse_sse(text):
    events = []
    current_event = None
    data_lines = []
    for line in text.splitlines():
        if line.startswith("event:"):
            current_event = line.split(":", 1)[1].strip()
        elif line.startswith("data:"):
            data_lines.append(line.split(":", 1)[1].strip())
        elif not line and current_event:
            events.append((current_event, json.loads("".join(data_lines))))
            current_event = None
            data_lines = []
    return events


def payload(content="Where is my order?", turns=None):
    return {
        "session_id": 900013,
        "customer_email": "t9.customer@example.com",
        "title": "T9 chat",
        "messages": turns or [{"role": "CUSTOMER", "content": content}],
        "linked_order": {
            "order_id": 1,
            "order_number": "ORD-T9-1",
            "status": "SHIPPED",
            "tracking_number": "TRACK-T9",
            "total_amount": "25.98",
            "created_at": "2026-12-02T10:00:00",
        },
        "orders": [
            {
                "order_id": 1,
                "order_number": "ORD-T9-1",
                "status": "SHIPPED",
                "tracking_number": "TRACK-T9",
                "total_amount": "25.98",
                "created_at": "2026-12-02T10:00:00",
            }
        ],
        "products": [
            {"sku": "MUG-001", "name": "Ceramic Mug", "stock": 24, "price": "12.99"}
        ],
    }


def test_stream_returns_real_chunks_and_intent(caplog):
    fake = FakeStreamClient(chunks=["Hello", " there"])
    client = client_with(fake)

    with caplog.at_level(logging.INFO):
        response = client.post("/chat/stream", json=payload())

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/event-stream")
    events = parse_sse(response.text)
    names = [name for name, _ in events]
    assert names == ["status", "delta", "delta", "intent", "done"]
    assert events[1][1]["content"] == "Hello"
    assert events[-1][1]["content"] == "Hello there"
    assert events[-1][1]["analysis"]["analysis_source"] == "AI"

    system_prompt = fake.messages[0]["content"]
    assert "ORD-T9-1" in system_prompt
    assert "MUG-001" in system_prompt
    assert "t9.customer@example.com" in system_prompt

    assert "Where is my order?" not in caplog.text
    assert "t9.customer@example.com" not in caplog.text


def test_missing_key_returns_error_event_without_fake_reply():
    fake = FakeStreamClient(stream_error=LlmAnalysisError(REASON_NOT_CONFIGURED))
    response = client_with(fake).post("/chat/stream", json=payload())

    assert response.status_code == 200
    events = parse_sse(response.text)
    assert [name for name, _ in events] == ["status", "error"]
    assert events[-1][1]["code"] == REASON_NOT_CONFIGURED
    assert "not configured" in events[-1][1]["message"].lower()


def test_intent_failure_degrades_to_rules_without_hiding_reply():
    fake = FakeStreamClient(
        chunks=["Your order is on the way."],
        complete_error=LlmAnalysisError(REASON_INVALID_JSON),
    )
    response = client_with(fake).post("/chat/stream", json=payload())

    events = parse_sse(response.text)
    assert [name for name, _ in events] == ["status", "delta", "intent", "done"]
    intent = events[-2][1]
    assert intent["analysis_source"] == "RULE_BASED"
    assert intent["error_message"] == REASON_INVALID_JSON
    assert intent["priority"] is None


def test_history_context_is_bounded_and_keeps_latest_turn():
    turns = [
        {"role": "CUSTOMER" if index % 2 == 0 else "AI", "content": f"old message {index}"}
        for index in range(20)
    ]
    turns.append({"role": "CUSTOMER", "content": "latest question"})
    fake = FakeStreamClient(chunks=["ok"])
    response = client_with(fake).post("/chat/stream", json=payload(turns=turns))

    assert response.status_code == 200
    assert len(fake.messages) == 13
    assert "latest question" in fake.messages[-1]["content"]
    assert "old message 0" not in fake.messages[1]["content"]


def test_empty_reply_is_reported_as_error():
    fake = FakeStreamClient(chunks=[])
    response = client_with(fake).post("/chat/stream", json=payload())

    events = parse_sse(response.text)
    assert [name for name, _ in events] == ["status", "error"]
    assert events[-1][1]["code"] == "LLM returned an empty response"
