package com.orderai.workbench.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * EN: Customer inquiry submission. order_id is optional: omit it (or send null) to submit an
 * inquiry with no order link. When present it must be an existing order id that belongs to the
 * submitting customer. 中文：客户咨询提交。order_id 可选：省略（或传 null）表示提交不带订单关联的咨询；提供时必须是 提交客户名下已存在的订单 id。
 */
public record InquiryCreateRequest(
    @JsonProperty("customer_email") String customerEmail,
    String subject,
    String body,
    @JsonProperty("order_id") Long orderId) {

  // EN: Backward-compatible constructor for callers/tests that build a 3-field request.
  // 中文：兼容构造器，供按三字段构造请求的调用方与测试使用。
  public InquiryCreateRequest(String customerEmail, String subject, String body) {
    this(customerEmail, subject, body, null);
  }
}
