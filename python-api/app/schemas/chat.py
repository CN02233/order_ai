"""Schemas for the T9 streaming chat endpoint.

EN: These models describe the context Java passes in. The Python service never reads
the business database; orders and products are untrusted display snapshots.
中文：这些模型描述 Java 传入的上下文。Python 服务绝不读取业务数据库；订单与商品只作为不可信展示快照。
"""
from enum import Enum

from pydantic import BaseModel, EmailStr, Field

from app.schemas.inquiry import AnalysisSource, InquiryCategory, InquiryPriority


class ChatRole(str, Enum):
    CUSTOMER = "CUSTOMER"
    AI = "AI"
    HUMAN = "HUMAN"
    SYSTEM = "SYSTEM"


class ChatTurn(BaseModel):
    role: ChatRole
    content: str


class OrderContext(BaseModel):
    order_id: int
    order_number: str
    status: str | None = None
    tracking_number: str | None = None
    total_amount: str | None = None
    created_at: str | None = None


class ProductContext(BaseModel):
    sku: str
    name: str
    stock: int | None = None
    price: str | None = None


class ChatStreamRequest(BaseModel):
    session_id: int
    customer_email: EmailStr
    title: str | None = None
    messages: list[ChatTurn] = Field(default_factory=list)
    linked_order: OrderContext | None = None
    orders: list[OrderContext] = Field(default_factory=list)
    products: list[ProductContext] = Field(default_factory=list)


class ChatIntent(BaseModel):
    category: InquiryCategory
    priority: InquiryPriority | None = None
    confidence: float = Field(ge=0.0, le=1.0)
    needs_human_review: bool
    analysis_source: AnalysisSource
    error_message: str | None = None
