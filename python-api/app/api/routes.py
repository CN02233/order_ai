"""HTTP endpoints for health checks and inquiry analysis.

EN: The route path and request fields are part of the public contract.
中文：路由路径和请求字段属于对外契约，保持不变。
"""
import json
from typing import Iterator

from fastapi import APIRouter, Depends
from fastapi.responses import StreamingResponse

from app.schemas.chat import ChatStreamRequest
from app.schemas.inquiry import AnalyzeInquiryRequest, AnalyzeInquiryResponse
from app.services.chat_service import ChatService
from app.services.inquiry_analysis_service import InquiryAnalysisService

router = APIRouter()
_analysis_service = InquiryAnalysisService()
_chat_service = ChatService()


def get_analysis_service() -> InquiryAnalysisService:
    """EN: Dependency seam for injecting a mocked analyzer in tests.

    中文：依赖注入点，便于测试时注入 Mock 分析器，无需外部网络。
    """
    return _analysis_service


def get_chat_service() -> ChatService:
    """EN: Dependency seam for injecting a fake chat client in tests.

    中文：依赖注入点，便于测试时注入假聊天客户端，无需外部网络。
    """
    return _chat_service


@router.get("/health")
def health():
    """EN: Report that the Python analysis service is available. 中文：报告 Python 分析服务可用。"""
    return {"status": "ok", "service": "inquiry-analysis"}


@router.post("/analyze-inquiry", response_model=AnalyzeInquiryResponse)
def analyze_inquiry(
    payload: AnalyzeInquiryRequest,
    service: InquiryAnalysisService = Depends(get_analysis_service),
) -> AnalyzeInquiryResponse:
    """EN: Classify an inquiry and flag cases needing human review.

    中文：对咨询进行分类，并标记是否需要人工审核。
    """
    return service.analyze(payload)


@router.post("/chat/stream")
def chat_stream(
    payload: ChatStreamRequest,
    service: ChatService = Depends(get_chat_service),
) -> StreamingResponse:
    """EN: Stream a real Groq reply as Server-Sent Events.

    中文：以 SSE 流式返回真实 Groq 回复。
    """

    def events() -> Iterator[str]:
        for event in service.stream(payload):
            yield f"event: {event['event']}\n"
            yield f"data: {json.dumps(event['data'], ensure_ascii=False)}\n\n"

    return StreamingResponse(
        events(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )
