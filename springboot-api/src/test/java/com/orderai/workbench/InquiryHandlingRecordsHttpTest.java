package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.entity.InquiryHandlingRecord;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * EN: T6-4 HTTP-layer tests for the read-only human operation-history endpoint and the enriched
 * management detail DTO. All assertions go through MockMvc — no test calls the repository to read
 * the endpoint's own output. Rows are seeded directly only to set up deterministic timestamps and
 * malformed legacy JSON that the write paths cannot produce.
 *
 * <p>中文：T6-4 针对只读人工操作历史接口与增强详情 DTO 的 HTTP 层测试。所有断言都经 MockMvc——测试不直接查 Repository
 * 来读取接口输出。仅在需要确定性时间戳与写入路径无法产生的损坏 JSON 时直接种入数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InquiryHandlingRecordsHttpTest {

  @Autowired MockMvc mockMvc;
  @Autowired InquiryRepository inquiries;
  @Autowired InquiryHandlingRecordRepository handlingRecords;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper objectMapper;

  private final List<Long> createdIds = new ArrayList<>();

  @AfterEach
  void cleanUpOnlyRowsCreatedByThisTest() {
    // EN: Delete only this test's own rows; never clear whole tables.
    // 中文：只删除本测试创建的记录，绝不清空整表。
    for (Long id : createdIds) {
      jdbc.update("DELETE FROM inquiry_handling_record WHERE inquiry_id = ?", id);
      jdbc.update("DELETE FROM inquiries WHERE id = ?", id);
    }
    createdIds.clear();
  }

  private Inquiry seedInquiry() {
    Inquiry inquiry =
        new Inquiry(
            "records-" + UUID.randomUUID(), "customer@example.com", "subject", "body", "REFUND");
    Inquiry saved = inquiries.saveAndFlush(inquiry);
    createdIds.add(saved.id);
    return saved;
  }

  private InquiryHandlingRecord addRecord(
      Inquiry inquiry,
      String action,
      String oldValue,
      String newValue,
      String operator,
      String note) {
    InquiryHandlingRecord record = new InquiryHandlingRecord();
    record.inquiry = inquiry;
    record.actionType = action;
    record.oldValue = oldValue;
    record.newValue = newValue;
    record.operatorId = operator;
    record.note = note;
    return handlingRecords.saveAndFlush(record);
  }

  // ---------------------------------------------------------------------------
  // HTTP endpoint: GET /api/inquiries/{id}/handling-records
  // ---------------------------------------------------------------------------

  @Test
  @DisplayName("GET handling-records returns 200 with the unified Page envelope")
  void handlingRecordsReturns200WithPageEnvelope() throws Exception {
    Inquiry inquiry = seedInquiry();
    addRecord(
        inquiry,
        "MANUAL_UPDATE",
        "{\"category\":\"REFUND\"}",
        "{\"category\":\"COMPLAINT\"}",
        "agent-1",
        "reviewed");

    mockMvc
        .perform(
            get("/api/inquiries/{id}/handling-records", inquiry.id)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("success"))
        .andExpect(jsonPath("$.data.content.length()").value(1))
        .andExpect(jsonPath("$.data.page.totalElements").value(1))
        .andExpect(jsonPath("$.data.page.totalPages").value(1))
        .andExpect(jsonPath("$.data.page.number").value(0))
        .andExpect(jsonPath("$.data.page.size").value(20));
  }

  @Test
  @DisplayName("GET handling-records returns 404 for a missing inquiry")
  void handlingRecordsReturns404ForMissingInquiry() throws Exception {
    mockMvc
        .perform(
            get("/api/inquiries/{id}/handling-records", 987654321L)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("Records are ordered by createdAt ASC then id ASC, stable across equal timestamps")
  void recordsAreOrderedByTimeThenId() throws Exception {
    Inquiry inquiry = seedInquiry();
    InquiryHandlingRecord first =
        addRecord(
            inquiry,
            "STATUS_CHANGE",
            "{\"status\":\"PENDING\"}",
            "{\"status\":\"IN_PROGRESS\"}",
            null,
            null);
    InquiryHandlingRecord second =
        addRecord(
            inquiry,
            "RESOLVE",
            "{\"status\":\"IN_PROGRESS\"}",
            "{\"status\":\"RESOLVED\"}",
            null,
            null);
    InquiryHandlingRecord third =
        addRecord(
            inquiry, "CLOSE", "{\"status\":\"RESOLVED\"}", "{\"status\":\"CLOSED\"}", null, null);

    // Force identical timestamps to prove the id tie-breaker.
    jdbc.update(
        "UPDATE inquiry_handling_record SET created_at = ? WHERE id IN (?, ?, ?)",
        LocalDateTime.of(2026, 11, 23, 10, 0, 0),
        first.id,
        second.id,
        third.id);

    MvcResult result =
        mockMvc
            .perform(
                get("/api/inquiries/{id}/handling-records", inquiry.id)
                    .param("size", "2")
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode page = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");

    // Page 0 must contain the two lowest ids in ascending id order.
    assertThat(page.path("content").get(0).path("id").asLong()).isEqualTo(first.id);
    assertThat(page.path("content").get(1).path("id").asLong()).isEqualTo(second.id);
    assertThat(page.path("page").path("totalElements").asInt()).isEqualTo(3);
    assertThat(page.path("page").path("totalPages").asInt()).isEqualTo(2);

    // Page 1 must contain the remaining row — no duplicate, no gap.
    MvcResult pageTwo =
        mockMvc
            .perform(
                get("/api/inquiries/{id}/handling-records", inquiry.id)
                    .param("page", "1")
                    .param("size", "2")
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode page2 = objectMapper.readTree(pageTwo.getResponse().getContentAsString()).path("data");
    assertThat(page2.path("content").get(0).path("id").asLong()).isEqualTo(third.id);
    assertThat(page2.path("page").path("number").asInt()).isEqualTo(1);
  }

  @Test
  @DisplayName("Client-supplied sort cannot override the stable (createdAt,id) order")
  void clientSortCannotOverrideStableOrder() throws Exception {
    Inquiry inquiry = seedInquiry();
    InquiryHandlingRecord a = addRecord(inquiry, "RESOLVE", null, null, null, null);
    InquiryHandlingRecord b = addRecord(inquiry, "CLOSE", null, null, null, null);
    jdbc.update(
        "UPDATE inquiry_handling_record SET created_at = ? WHERE id IN (?, ?)",
        LocalDateTime.of(2026, 11, 23, 11, 0, 0),
        a.id,
        b.id);

    MvcResult result =
        mockMvc
            .perform(
                get("/api/inquiries/{id}/handling-records", inquiry.id)
                    .param("sort", "id,desc")
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode page = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    // Despite sort=id,desc the fixed (createdAt,id) ASC wins.
    assertThat(page.path("content").get(0).path("id").asLong()).isEqualTo(a.id);
    assertThat(page.path("content").get(1).path("id").asLong()).isEqualTo(b.id);
  }

  @Test
  @DisplayName("old_value/new_value are JSON objects; operator_id and note nulls are returned")
  void snapshotsAreJsonObjectsAndNullsAreReturned() throws Exception {
    Inquiry inquiry = seedInquiry();
    addRecord(
        inquiry,
        "MANUAL_UPDATE",
        "{\"category\":\"REFUND\",\"priority\":\"LOW\"}",
        "{\"category\":\"COMPLAINT\",\"priority\":\"HIGH\",\"handled_by\":\"agent-9\"}",
        null,
        null);

    MvcResult result =
        mockMvc
            .perform(
                get("/api/inquiries/{id}/handling-records", inquiry.id)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content[0].action_type").value("MANUAL_UPDATE"))
            .andExpect(jsonPath("$.data.content[0].old_value.category").value("REFUND"))
            .andExpect(jsonPath("$.data.content[0].old_value.priority").value("LOW"))
            .andExpect(jsonPath("$.data.content[0].new_value.category").value("COMPLAINT"))
            .andExpect(jsonPath("$.data.content[0].new_value.handled_by").value("agent-9"))
            .andReturn();
    JsonNode first =
        objectMapper
            .readTree(result.getResponse().getContentAsString())
            .path("data")
            .path("content")
            .get(0);
    // @JsonInclude(NON_NULL) omits null fields; they must never appear as literal "null" strings.
    assertThat(first.has("operator_id")).isFalse();
    assertThat(first.has("note")).isFalse();
    assertThat(first.path("old_value").isObject()).isTrue();
  }

  @Test
  @DisplayName("Unknown JSON fields are preserved and malformed legacy JSON degrades safely")
  void unknownFieldsPreservedAndMalformedJsonDegrades() throws Exception {
    Inquiry inquiry = seedInquiry();
    addRecord(
        inquiry,
        "MANUAL_UPDATE",
        "{\"category\":\"REFUND\",\"future_field\":\"keep-me\"}",
        "this is not json {",
        "agent-2",
        "note");

    MvcResult result =
        mockMvc
            .perform(
                get("/api/inquiries/{id}/handling-records", inquiry.id)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andReturn();
    String body = result.getResponse().getContentAsString();
    JsonNode first = objectMapper.readTree(body).path("data").path("content").get(0);
    // Unknown field preserved.
    assertThat(first.path("old_value").path("future_field").asText()).isEqualTo("keep-me");
    // Malformed new_value degraded to null/absent — no exception, no stack trace, list still
    // readable.
    assertThat(first.has("new_value")).isFalse();
    assertThat(body).doesNotContain("not json");
    assertThat(body).doesNotContain("Exception");
  }

  @Test
  @DisplayName("Querying history does not mutate history rows or inquiry business state")
  void queryIsReadOnly() throws Exception {
    Inquiry inquiry = seedInquiry();
    // EN: Persist a known business state directly so the read-only assertion compares committed
    // data.
    // 中文：直接持久化一个确定的业务状态，使只读断言比较的是已提交数据。
    jdbc.update("UPDATE inquiries SET status = 'PENDING' WHERE id = ?", inquiry.id);
    long versionBefore = inquiries.findById(inquiry.id).orElseThrow().version;
    addRecord(
        inquiry, "RESOLVE", "{\"status\":\"PENDING\"}", "{\"status\":\"RESOLVED\"}", null, null);
    long recordsBefore = handlingRecords.findByInquiry_IdOrderByCreatedAtAsc(inquiry.id).size();

    mockMvc
        .perform(
            get("/api/inquiries/{id}/handling-records", inquiry.id)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    Inquiry reloaded = inquiries.findById(inquiry.id).orElseThrow();
    assertThat(reloaded.status).isEqualTo("PENDING");
    assertThat(reloaded.version).isEqualTo(versionBefore);
    assertThat(handlingRecords.findByInquiry_IdOrderByCreatedAtAsc(inquiry.id))
        .hasSize((int) recordsBefore);
  }

  // ---------------------------------------------------------------------------
  // Detail DTO: handled_by / handling_note read-back
  // ---------------------------------------------------------------------------

  @Test
  @DisplayName("Detail DTO returns handled_by and handling_note from the inquiry row")
  void detailDtoReturnsHandledByAndNote() throws Exception {
    Inquiry inquiry = seedInquiry();
    inquiry.handledBy = "agent-42";
    inquiry.handlingNote = "called customer, refund approved";
    inquiry.handledAt = LocalDateTime.of(2026, 11, 23, 12, 0);
    inquiries.saveAndFlush(inquiry);

    mockMvc
        .perform(get("/api/inquiries/{id}", inquiry.id).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.handled_by").value("agent-42"))
        .andExpect(jsonPath("$.data.handling_note").value("called customer, refund approved"))
        .andExpect(jsonPath("$.data.handled_at").exists());
  }

  @Test
  @DisplayName("Detail DTO omits null handled_by/handling_note without breaking old fields")
  void detailDtoOmitsNullHandlingFields() throws Exception {
    Inquiry inquiry = seedInquiry();

    MvcResult result =
        mockMvc
            .perform(get("/api/inquiries/{id}", inquiry.id).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.id").value(inquiry.id))
            .andExpect(jsonPath("$.data.category").value("REFUND"))
            .andReturn();
    String body = result.getResponse().getContentAsString();
    JsonNode data = objectMapper.readTree(body).path("data");
    // Management DTO has no NON_NULL annotation: null fields serialize as JSON null (the frontend
    // renders a placeholder). What matters is that old fields remain intact and no exception leaks.
    assertThat(data.path("handled_by").isNull()).isTrue();
    assertThat(data.path("handling_note").isNull()).isTrue();
    assertThat(body).doesNotContain("Exception");
  }
}
