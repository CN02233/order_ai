package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * EN: Complete result of classifying and saving an inquiry, also returned on idempotency replay.
 * suggested_reply is nullable; error_message is internal and never exposed here. analysis_status
 * reflects the newest analysis attempt: on a replay it is read from the persisted
 * inquiries.analysis_status, so a failed attempt stays FAILED even when an older current analysis
 * still exists. analysis_error is a fixed safe code from the persisted failed history row, never
 * raw exception text or customer content. 中文：咨询分类与保存的完整结果，幂等重放时同样返回此结构。suggested_reply
 * 可空；error_message 属于内部信息，绝不在此暴露。 analysis_status 表示最新一次分析尝试：重放时读取已落库的
 * inquiries.analysis_status，因此即使仍有较早的 current 分析，失败尝试依然显示 FAILED。analysis_error
 * 是来自已落库失败历史行的固定安全码，绝不是原始异常文本或客户内容。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InquiryResponse(
    @JsonProperty("id") Long inquiryId,
    String category,
    @JsonProperty("ai_category") String aiCategory,
    Double confidence,
    @JsonProperty("needs_human_review") Boolean needsHumanReview,
    @JsonProperty("suggested_reply") String suggestedReply,
    @JsonProperty("analysis_source") String analysisSource,
    @JsonProperty("analysis_status") String analysisStatus,
    @JsonProperty("analysis_error") String analysisError,
    Boolean replayed) {}
