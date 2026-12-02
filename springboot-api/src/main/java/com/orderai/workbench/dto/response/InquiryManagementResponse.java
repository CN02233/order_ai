package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.orderai.workbench.entity.Inquiry;
import java.time.LocalDateTime;

/**
 * EN: Management list/detail view. Business status/priority and their sources come from the inquiry
 * row. analysis_status is the authoritative newest-attempt state and is read directly from
 * inquiries.analysis_status: a failed newer attempt is reported as FAILED while the older current
 * analysis result stays visible. The AI result fields belong to the current successful analysis;
 * they are null when no such analysis exists and are never reconstructed from a failed attempt.
 * error_message stays internal and is never exposed here.
 *
 * <p>中文：管理列表/详情视图。业务状态/优先级及来源取自咨询主记录。analysis_status 是最新一次分析尝试状态的权威来源， 直接读取
 * inquiries.analysis_status：最新尝试失败时显示 FAILED，此前成功的 current 分析结果仍然保留可见。 AI 结果字段属于当前生效的成功分析；没有
 * current 时为 null，绝不从失败尝试拼造结果。error_message 属于内部信息，绝不在此暴露。
 */
public record InquiryManagementResponse(
    Long id,
    @JsonProperty("customer_email") String customerEmail,
    @JsonProperty("order_id") Long orderId,
    @JsonProperty("order_number") String orderNumber,
    String subject,
    String body,
    String category,
    @JsonProperty("ai_category") String aiCategory,
    Double confidence,
    @JsonProperty("needs_human_review") Boolean needsHumanReview,
    @JsonProperty("suggested_reply") String suggestedReply,
    @JsonProperty("analysis_source") String analysisSource,
    String status,
    String priority,
    @JsonProperty("category_source") String categorySource,
    @JsonProperty("priority_source") String prioritySource,
    @JsonProperty("handled_by") String handledBy,
    @JsonProperty("handled_at") LocalDateTime handledAt,
    @JsonProperty("handling_note") String handlingNote,
    @JsonProperty("analysis_status") String analysisStatus,
    @JsonProperty("created_at") LocalDateTime createdAt) {

  /**
   * EN: Single mapping shared by list, detail and the legacy PUT path. analysis_status comes only
   * from the inquiry row; the current analysis snapshot (AI category/priority/confidence/review
   * flag/reply/source) is maintained on that row by AnalysisFieldApplier, so no status lookup over
   * inquiry_analysis is needed here and a failed attempt can never be mistaken for SUCCESS.
   * 中文：列表、详情与旧 PUT 共用的单一映射。analysis_status 只取咨询主记录；当前分析结果快照（AI 分类/优先级/置信度/复核标记/建议回复/来源） 由
   * AnalysisFieldApplier 维护在同一行上，因此这里无需查询 inquiry_analysis 状态，失败尝试也绝不会被误报为 SUCCESS。
   */
  public static InquiryManagementResponse from(Inquiry inquiry) {
    return new InquiryManagementResponse(
        inquiry.id,
        inquiry.customerEmail,
        inquiry.orderId,
        inquiry.orderNumber,
        inquiry.subject,
        inquiry.body,
        inquiry.category,
        inquiry.aiCategory,
        inquiry.confidence,
        inquiry.needsHumanReview,
        inquiry.suggestedReply,
        inquiry.analysisSource,
        inquiry.status,
        inquiry.priority,
        inquiry.categorySource,
        inquiry.prioritySource,
        inquiry.handledBy,
        inquiry.handledAt,
        inquiry.handlingNote,
        inquiry.analysisStatus,
        inquiry.createdAt);
  }
}
