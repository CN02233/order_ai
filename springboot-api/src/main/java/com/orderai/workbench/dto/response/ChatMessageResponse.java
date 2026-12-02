package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.orderai.workbench.entity.ChatMessage;
import java.time.LocalDateTime;

/** EN: Public chat message view. 中文：聊天消息对外视图。 */
public record ChatMessageResponse(
    Long id,
    @JsonProperty("session_id") Long sessionId,
    Long sequence,
    @JsonProperty("sender_type") String senderType,
    @JsonProperty("message_type") String messageType,
    String content,
    @JsonProperty("processing_status") String processingStatus,
    @JsonProperty("error_code") String errorCode,
    @JsonProperty("analysis_id") Long analysisId,
    @JsonProperty("created_at") LocalDateTime createdAt) {

  public static ChatMessageResponse from(ChatMessage message) {
    return new ChatMessageResponse(
        message.id,
        message.sessionId,
        message.sequence,
        message.senderType,
        message.messageType,
        message.content,
        message.processingStatus,
        message.errorCode,
        message.analysisId,
        message.createdAt);
  }
}
