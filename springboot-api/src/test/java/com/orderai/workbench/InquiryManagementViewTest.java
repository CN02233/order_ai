package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orderai.workbench.controller.InquiryController;
import com.orderai.workbench.dto.response.InquiryManagementResponse;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.service.InquiryService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

/**
 * EN: T7-2 read-only DTO contract tests. analysis_status is the authoritative newest-attempt state
 * read from the inquiry row; the current analysis snapshot on the same row remains visible even
 * when the newest attempt failed. No analysis-history status lookup is used by list or detail.
 * 中文：T7-2 只读 DTO 契约测试。analysis_status 是取自咨询主记录的权威最新尝试状态；即使最新尝试失败，同一行上的当前分析 快照依然可见。列表与详情都不再查询分析历史状态。
 */
class InquiryManagementViewTest {
  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new JavaTimeModule());
  private static final LocalDateTime HANDLED_AT = LocalDateTime.of(2026, 11, 21, 9, 30);

  private Inquiry row(long id, Long analysisId, String analysisStatus) {
    Inquiry row =
        new Inquiry(
            "view-key-" + id,
            "customer@example.com",
            "Refund question",
            "PRIVATE_BODY",
            "REFUND",
            "ORDER_QUERY",
            0.86,
            true,
            "We will check the order.",
            "AI");
    row.id = id;
    row.status = "IN_PROGRESS";
    row.priority = "URGENT";
    row.categorySource = "HUMAN";
    row.prioritySource = "HUMAN";
    row.handledAt = HANDLED_AT;
    row.currentAnalysisId = analysisId;
    row.analysisStatus = analysisStatus;
    return row;
  }

  @Test
  @DisplayName("List copies analysis_status from each inquiry row without any history lookup")
  void listReturnsAllFieldsFromInquiryRows() {
    Inquiry first = row(7L, 100L, "FAILED");
    Inquiry second = row(8L, 101L, "SUCCESS");
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findAll(ArgumentMatchers.<Specification<Inquiry>>any(), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(first, second)));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    var response = controller.list(null, null, null, null, null, PageRequest.of(0, 10));
    List<InquiryManagementResponse> views = response.data().getContent();

    assertThat(views).hasSize(2);
    InquiryManagementResponse view = views.get(0);
    assertThat(view.status()).isEqualTo("IN_PROGRESS");
    assertThat(view.priority()).isEqualTo("URGENT");
    assertThat(view.categorySource()).isEqualTo("HUMAN");
    assertThat(view.prioritySource()).isEqualTo("HUMAN");
    assertThat(view.handledAt()).isEqualTo(HANDLED_AT);
    assertThat(view.analysisStatus()).isEqualTo("FAILED");
    assertThat(views.get(1).analysisStatus()).isEqualTo("SUCCESS");

    JsonNode json = MAPPER.valueToTree(view);
    assertThat(json.get("status").asText()).isEqualTo("IN_PROGRESS");
    assertThat(json.get("priority").asText()).isEqualTo("URGENT");
    assertThat(json.get("category_source").asText()).isEqualTo("HUMAN");
    assertThat(json.get("priority_source").asText()).isEqualTo("HUMAN");
    assertThat(json.has("handled_at")).isTrue();
    assertThat(json.get("analysis_status").asText()).isEqualTo("FAILED");
  }

  @Test
  @DisplayName("Detail copies analysis_status and the current AI snapshot from the inquiry row")
  void detailReturnsAllFieldsFromInquiryRow() {
    Inquiry row = row(8L, 200L, "FAILED");
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findById(8L)).thenReturn(Optional.of(row));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    InquiryManagementResponse view = controller.detail(8L).data();

    assertThat(view.status()).isEqualTo("IN_PROGRESS");
    assertThat(view.priority()).isEqualTo("URGENT");
    assertThat(view.categorySource()).isEqualTo("HUMAN");
    assertThat(view.prioritySource()).isEqualTo("HUMAN");
    assertThat(view.handledAt()).isEqualTo(HANDLED_AT);
    assertThat(view.analysisStatus()).isEqualTo("FAILED");
    assertThat(view.aiCategory()).isEqualTo("ORDER_QUERY");
    assertThat(view.suggestedReply()).isEqualTo("We will check the order.");
    assertThat(MAPPER.valueToTree(view).get("analysis_status").asText()).isEqualTo("FAILED");
  }

  @Test
  @DisplayName("Human priority and category sources are never replaced by analysis priority")
  void humanFieldsAreNotOverwrittenByAnalysisPriority() {
    Inquiry row = row(9L, 300L, "FAILED");
    row.category = "COMPLAINT";
    row.categorySource = "HUMAN";
    row.priority = "LOW";
    row.prioritySource = "HUMAN";
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findById(9L)).thenReturn(Optional.of(row));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    InquiryManagementResponse view = controller.detail(9L).data();

    assertThat(view.priority()).isEqualTo("LOW");
    assertThat(view.prioritySource()).isEqualTo("HUMAN");
    assertThat(view.category()).isEqualTo("COMPLAINT");
    assertThat(view.categorySource()).isEqualTo("HUMAN");
    assertThat(view.analysisStatus()).isEqualTo("FAILED");
  }

  @Test
  @DisplayName("Newest failed attempt reports FAILED and keeps the older current AI result")
  void failedNewestKeepsOldCurrentFields() {
    Inquiry row = row(10L, 400L, "FAILED");
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findById(10L)).thenReturn(Optional.of(row));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    InquiryManagementResponse view = controller.detail(10L).data();

    assertThat(view.analysisStatus()).isEqualTo("FAILED");
    assertThat(view.aiCategory()).isEqualTo("ORDER_QUERY");
    assertThat(view.analysisSource()).isEqualTo("AI");
    assertThat(view.suggestedReply()).isEqualTo("We will check the order.");
  }

  @Test
  @DisplayName("No current analysis reports the persisted status and fabricates no AI fields")
  void noCurrentAnalysisDoesNotFabricateResult() {
    Inquiry row = row(11L, null, "FAILED");
    row.aiCategory = null;
    row.confidence = null;
    row.needsHumanReview = null;
    row.suggestedReply = null;
    row.analysisSource = null;
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findById(11L)).thenReturn(Optional.of(row));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    InquiryManagementResponse view = controller.detail(11L).data();

    assertThat(view.analysisStatus()).isEqualTo("FAILED");
    assertThat(view.aiCategory()).isNull();
    assertThat(view.confidence()).isNull();
    assertThat(view.needsHumanReview()).isNull();
    assertThat(view.suggestedReply()).isNull();
    assertThat(view.analysisSource()).isNull();
    assertThat(MAPPER.valueToTree(view).get("analysis_status").asText()).isEqualTo("FAILED");
  }

  @Test
  @DisplayName("NULL analysis_status is never inferred from analysis_source in list or detail")
  void nullAnalysisStatusIsNotInferredInViews() {
    // EN: Both rows have a NULL persisted status; one still carries an AI source/snapshot, so any
    //     source-based inference would show up as SUCCESS. 中文：两行的已落库状态都是 NULL；其中一行仍带 AI 来源与快照，
    //     任何基于来源的推导都会暴露成 SUCCESS。
    Inquiry withAiSource = row(13L, 700L, null);
    Inquiry withoutAiSource = row(14L, null, null);
    withoutAiSource.analysisSource = null;
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findAll(ArgumentMatchers.<Specification<Inquiry>>any(), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(withAiSource, withoutAiSource)));
    when(repo.findById(13L)).thenReturn(Optional.of(withAiSource));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    List<InquiryManagementResponse> views =
        controller.list(null, null, null, null, null, PageRequest.of(0, 10)).data().getContent();

    assertThat(views).hasSize(2);
    assertThat(views.get(0).analysisStatus()).isNull();
    assertThat(views.get(0).analysisSource()).isEqualTo("AI");
    assertThat(views.get(1).analysisStatus()).isNull();
    JsonNode listJson = MAPPER.valueToTree(views.get(0));
    assertThat(listJson.has("analysis_status")).isTrue();
    assertThat(listJson.get("analysis_status").isNull()).isTrue();

    InquiryManagementResponse detail = controller.detail(13L).data();
    assertThat(detail.analysisStatus()).isNull();
    assertThat(detail.analysisSource()).isEqualTo("AI");
    assertThat(MAPPER.valueToTree(detail).get("analysis_status").isNull()).isTrue();
  }

  @Test
  @DisplayName("Closed inquiry still returns its business status independently of analysis status")
  void closedInquiryReturnsBusinessStatus() {
    Inquiry row = row(12L, 600L, "SUCCESS");
    row.status = "CLOSED";
    InquiryRepository repo = mock(InquiryRepository.class);
    when(repo.findById(12L)).thenReturn(Optional.of(row));
    InquiryController controller = new InquiryController(mock(InquiryService.class), repo);

    InquiryManagementResponse view = controller.detail(12L).data();

    assertThat(view.status()).isEqualTo("CLOSED");
    assertThat(view.analysisStatus()).isEqualTo("SUCCESS");
    assertThat(MAPPER.valueToTree(view).get("status").asText()).isEqualTo("CLOSED");
  }
}
