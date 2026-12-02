"""T9 chat orchestration: stream a real LLM reply and derive a safe internal intent."""
import logging
from typing import Iterator

from app.domain.classifier import classify
from app.domain.review import needs_human_review
from app.infrastructure.llm.analyzer import GroqLlmAnalyzer, LlmAnalyzer
from app.infrastructure.llm.client import ChatClient, GroqChatClient
from app.infrastructure.llm.errors import (
    REASON_API_ERROR,
    REASON_EMPTY_RESPONSE,
    REASON_INVALID_RESULT,
    LlmAnalysisError,
)
from app.infrastructure.llm.prompts import CHAT_SYSTEM_PROMPT, build_chat_messages
from app.request_context import get_request_id
from app.schemas.chat import ChatIntent, ChatStreamRequest
from app.schemas.inquiry import AnalysisSource, InquiryCategory

logger = logging.getLogger("order_ai")

SAFE_ERROR_MESSAGES = {
    "LLM is not configured": "AI service is not configured. Please try again later.",
    "LLM request timed out": "AI request timed out. Please try again.",
    "LLM request failed": "AI service is unavailable. Please try again.",
    "LLM returned an empty response": "AI service returned no reply. Please try again.",
    "LLM returned invalid JSON": "AI service returned an invalid reply. Please try again.",
    "LLM returned an invalid analysis result": "AI service returned an invalid reply. Please try again.",
}

DEFAULT_SAFE_ERROR = "AI service is unavailable. Please try again."


class ChatService:
    """EN: Stream chat replies without fabricating tokens when the LLM is unavailable.

    中文：流式返回聊天回复；LLM 不可用时绝不伪造 token。
    """

    def __init__(self, client: ChatClient | None = None, analyzer: LlmAnalyzer | None = None):
        self._client: ChatClient = client or GroqChatClient()
        self._analyzer: LlmAnalyzer = analyzer or GroqLlmAnalyzer(client=self._client)

    def stream(self, request: ChatStreamRequest) -> Iterator[dict]:
        yield {"event": "status", "data": {"status": "thinking"}}

        latest = self._latest_customer_message(request)
        if latest is None:
            yield self._error(REASON_INVALID_RESULT)
            return

        collected: list[str] = []
        try:
            for delta in self._client.stream(CHAT_SYSTEM_PROMPT, build_chat_messages(request)):
                collected.append(delta)
                yield {"event": "delta", "data": {"content": delta}}
            reply = "".join(collected).strip()
            if not reply:
                raise LlmAnalysisError(REASON_EMPTY_RESPONSE)
        except LlmAnalysisError as error:
            yield self._error(error.reason)
            return
        except Exception:
            yield self._error(REASON_API_ERROR)
            return

        intent = self._analyze_intent(latest)
        logger.info(
            "chat_stream_completed request_id=%s session_id=%s source=%s reply_chars=%s",
            get_request_id(),
            request.session_id,
            intent.analysis_source.value,
            len(reply),
        )
        yield {"event": "intent", "data": intent.model_dump(mode="json")}
        yield {
            "event": "done",
            "data": {"content": reply, "analysis": intent.model_dump(mode="json")},
        }

    def _analyze_intent(self, latest: str) -> ChatIntent:
        try:
            analysis = self._analyzer.analyze("chat", latest)
            return ChatIntent(
                category=analysis.category,
                priority=analysis.priority,
                confidence=analysis.confidence,
                needs_human_review=needs_human_review(analysis.category.value),
                analysis_source=AnalysisSource.AI,
                error_message=None,
            )
        except LlmAnalysisError as error:
            # EN: Reply and intent are separate calls. A failed intent call degrades to rules
            #     but never invalidates the already generated customer reply.
            # 中文：回复与意图是两次调用。意图失败降级为规则，绝不推翻已经生成的客户回复。
            category_value = classify(latest)
            return ChatIntent(
                category=InquiryCategory(category_value),
                priority=None,
                confidence=1.0,
                needs_human_review=needs_human_review(category_value),
                analysis_source=AnalysisSource.RULE_BASED,
                error_message=error.reason,
            )

    @staticmethod
    def _latest_customer_message(request: ChatStreamRequest) -> str | None:
        for turn in reversed(request.messages):
            if turn.role.value == "CUSTOMER" and turn.content.strip():
                return turn.content.strip()
        return None

    @staticmethod
    def _error(code: str) -> dict:
        return {
            "event": "error",
            "data": {
                "code": code,
                "message": SAFE_ERROR_MESSAGES.get(code, DEFAULT_SAFE_ERROR),
            },
        }
