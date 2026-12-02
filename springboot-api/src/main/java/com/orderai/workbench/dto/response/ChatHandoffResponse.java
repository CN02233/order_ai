package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;

/** EN: Result of a handoff or AI-resume transition. 中文：转人工或恢复 AI 的结果。 */
public record ChatHandoffResponse(
    @JsonProperty("session_id") Long sessionId,
    String status,
    @JsonProperty("message_id") Long messageId) {}
