package com.orderai.workbench.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;

/** EN: Request body for creating a T9 chat session. 中文：创建 T9 会话的请求体。 */
public record ChatSessionCreateRequest(
    @JsonProperty("customer_email") String customerEmail,
    String title,
    @JsonProperty("order_id") Long orderId) {}
