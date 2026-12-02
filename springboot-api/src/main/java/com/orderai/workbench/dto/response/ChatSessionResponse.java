package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.orderai.workbench.entity.ChatSession;
import java.time.LocalDateTime;

/** EN: Public session view. 中文：会话对外视图。 */
public record ChatSessionResponse(
    Long id,
    @JsonProperty("customer_email") String customerEmail,
    String title,
    String status,
    @JsonProperty("order_id") Long orderId,
    @JsonProperty("order_number") String orderNumber,
    @JsonProperty("inquiry_id") Long inquiryId,
    @JsonProperty("analysis_status") String analysisStatus,
    String category,
    String priority,
    @JsonProperty("created_at") LocalDateTime createdAt,
    @JsonProperty("updated_at") LocalDateTime updatedAt,
    @JsonProperty("last_message_at") LocalDateTime lastMessageAt,
    @JsonProperty("last_message_preview") String lastMessagePreview) {

  public static ChatSessionResponse from(ChatSession session, String lastMessagePreview) {
    return new ChatSessionResponse(
        session.id,
        session.customerEmail,
        session.title,
        session.status,
        session.orderId,
        session.orderNumber,
        session.inquiryId,
        session.analysisStatus,
        session.category,
        session.priority,
        session.createdAt,
        session.updatedAt,
        session.lastMessageAt,
        lastMessagePreview);
  }
}
