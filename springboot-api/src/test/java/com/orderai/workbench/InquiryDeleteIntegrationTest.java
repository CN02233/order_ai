package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.controller.InquiryController;
import com.orderai.workbench.dto.request.InquiryHandlingUpdateRequest;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.service.InquiryService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/**
 * EN: T7-4 restricted-delete tests on a real H2 database (MODE=MySQL) with real transactions, real
 * row locks and MockMvc HTTP calls. The remote Python endpoint is the only stub. Concurrency cases
 * use real threads and latches. H2 lock semantics are NOT presented as InnoDB verification; the
 * real MySQL check is a separate manual phase.
 *
 * <p>中文：T7-4 限制删除测试，运行在真实 H2（MODE=MySQL）上，使用真实事务、真实行锁与 MockMvc HTTP 调用。远程 Python 端点是唯一桩。并发用例使用真实线程与
 * latch。H2 的锁语义不冒充 InnoDB 验证；真实 MySQL 检查是单独的阶段。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:orderai_t74;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
    })
class InquiryDeleteIntegrationTest {
  private static final String EMAIL = "t74.customer@example.com";
  private static final String SUBJECT = "T74 subject";
  private static final String BODY = "T74 body about an order";

  static HttpServer server;
  static DeleteStubHandler handler;

  @DynamicPropertySource
  static void configureStub(DynamicPropertyRegistry registry) throws IOException {
    if (server == null) {
      handler = new DeleteStubHandler();
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/analyze-inquiry", handler);
      server.setExecutor(Executors.newCachedThreadPool());
      server.start();
    }
    registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
    registry.add("app.ai.read-timeout-seconds", () -> "5");
    registry.add("app.ai.connect-timeout-seconds", () -> "3");
  }

  @AfterAll
  static void stopStub() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  @Autowired InquiryService service;
  @Autowired InquiryRepository inquiries;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mockMvc;
  @Autowired ObjectMapper objectMapper;

  private final List<Long> createdIds = new ArrayList<>();

  @BeforeEach
  void resetStub() {
    handler.reset();
    handler.defaultResponse = new StubResponse(200, aiJson("ORDER_QUERY", "HIGH", false), 0);
  }

  @AfterEach
  void cleanUpOnlyOwnRows() {
    for (Long id : createdIds) {
      jdbc.update("DELETE FROM inquiry_handling_record WHERE inquiry_id = ?", id);
      jdbc.update("DELETE FROM inquiry_analysis WHERE inquiry_id = ?", id);
      jdbc.update("DELETE FROM inquiries WHERE id = ?", id);
    }
    createdIds.clear();
  }

  private Inquiry seed() {
    Inquiry i = new Inquiry("t74-" + UUID.randomUUID(), EMAIL, SUBJECT, BODY, null);
    Inquiry saved = inquiries.saveAndFlush(i);
    createdIds.add(saved.id);
    return saved;
  }

  private void insertAnalysis(long id, int version, String status) {
    // EN: created_at is populated by JPA @CreationTimestamp; a raw JDBC insert must supply it.
    // 中文：created_at 由 JPA @CreationTimestamp 填充；原生 JDBC 插入必须显式提供。
    jdbc.update(
        "INSERT INTO inquiry_analysis (inquiry_id, version, status, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
        id,
        version,
        status);
  }

  private void insertHandling(long id, String actionType) {
    jdbc.update(
        "INSERT INTO inquiry_handling_record (inquiry_id, action_type, created_at) VALUES (?, ?, CURRENT_TIMESTAMP)",
        id,
        actionType);
  }

  private long countAnalysis(long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM inquiry_analysis WHERE inquiry_id = ?", Long.class, id);
  }

  private long countHandling(long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM inquiry_handling_record WHERE inquiry_id = ?", Long.class, id);
  }

  // ------------------------------------------------------------------ business guards

  @Test
  @DisplayName("1: deleting a missing inquiry returns 404 with the original message")
  void deleteMissingReturns404() throws Exception {
    mockMvc
        .perform(delete("/api/inquiries/{id}", 987654321L))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value("error"))
        .andExpect(jsonPath("$.message").value("Inquiry not found"));
  }

  @Test
  @DisplayName("2: no-history inquiry is deleted with 200 and really disappears")
  void deleteNoHistorySucceeds() throws Exception {
    Inquiry row = seed();

    mockMvc
        .perform(delete("/api/inquiries/{id}", row.id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("success"))
        .andExpect(jsonPath("$.data").value(nullValue()));

    assertThat(inquiries.findById(row.id)).isEmpty();
    assertThat(countAnalysis(row.id)).isZero();
    assertThat(countHandling(row.id)).isZero();
    createdIds.remove(row.id); // already deleted; cleanup must not re-delete

    mockMvc.perform(delete("/api/inquiries/{id}", row.id)).andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("3: AI analysis history blocks deletion with INQUIRY_HAS_ANALYSIS_HISTORY")
  void deleteWithAnalysisHistoryBlocked() throws Exception {
    Inquiry row = seed();
    insertAnalysis(row.id, 1, "SUCCESS");

    mockMvc
        .perform(delete("/api/inquiries/{id}", row.id))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("INQUIRY_HAS_ANALYSIS_HISTORY"));

    assertThat(inquiries.findById(row.id)).isPresent();
    assertThat(countAnalysis(row.id)).isEqualTo(1);
  }

  @Test
  @DisplayName("4: manual handling history blocks deletion with INQUIRY_HAS_HANDLING_HISTORY")
  void deleteWithHandlingHistoryBlocked() throws Exception {
    Inquiry row = seed();
    insertHandling(row.id, "MANUAL_UPDATE");

    mockMvc
        .perform(delete("/api/inquiries/{id}", row.id))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("INQUIRY_HAS_HANDLING_HISTORY"));

    assertThat(inquiries.findById(row.id)).isPresent();
    assertThat(countHandling(row.id)).isEqualTo(1);
  }

  @Test
  @DisplayName("5: both histories block deletion with INQUIRY_HAS_HISTORY")
  void deleteWithBothHistoriesBlocked() throws Exception {
    Inquiry row = seed();
    insertAnalysis(row.id, 1, "FAILED");
    insertHandling(row.id, "STATUS_CHANGE");

    mockMvc
        .perform(delete("/api/inquiries/{id}", row.id))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("INQUIRY_HAS_HISTORY"));

    assertThat(inquiries.findById(row.id)).isPresent();
    assertThat(countAnalysis(row.id)).isEqualTo(1);
    assertThat(countHandling(row.id)).isEqualTo(1);
  }

  @Test
  @DisplayName("6: PROCESSING analysis wins over other history guards")
  void deleteWithProcessingWins() throws Exception {
    Inquiry row = seed();
    insertAnalysis(row.id, 1, "SUCCESS");
    insertAnalysis(row.id, 2, "PROCESSING");
    insertHandling(row.id, "MANUAL_UPDATE");

    mockMvc
        .perform(delete("/api/inquiries/{id}", row.id))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("INQUIRY_ANALYSIS_IN_PROGRESS"));

    assertThat(inquiries.findById(row.id)).isPresent();
    assertThat(countAnalysis(row.id)).isEqualTo(2);
    assertThat(countHandling(row.id)).isEqualTo(1);
  }

  // ------------------------------------------------------------------ DB exception mapping
  // (outside tx)

  @Test
  @DisplayName(
      "7: recognized FK constraint is mapped to 409 INQUIRY_DELETE_CONFLICT outside the transaction")
  void fkConflictMappedTo409() {
    InquiryService stubService = mock(InquiryService.class);
    InquiryRepository stubRepo = mock(InquiryRepository.class);
    InquiryController controller = new InquiryController(stubService, stubRepo);
    DataIntegrityViolationException db =
        new DataIntegrityViolationException(
            "could not execute statement",
            new RuntimeException(
                "Cannot delete parent row: constraint fk_inquiry_analysis_inquiry FOREIGN KEY"));

    doThrow(db).when(stubService).delete(anyLong());

    assertThatThrownBy(() -> controller.delete(1L))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> {
              ResponseStatusException rse = (ResponseStatusException) e;
              assertThat(rse.getStatusCode().value()).isEqualTo(409);
              assertThat(rse.getReason()).isEqualTo("INQUIRY_DELETE_CONFLICT");
            });
  }

  @Test
  @DisplayName("7b: unrecognized integrity error is NOT masked as a delete conflict")
  void unknownIntegrityErrorStaysServerError() {
    InquiryService stubService = mock(InquiryService.class);
    InquiryController controller =
        new InquiryController(stubService, mock(InquiryRepository.class));
    DataIntegrityViolationException db =
        new DataIntegrityViolationException(
            "could not execute statement", new RuntimeException("constraint uq_something_else"));

    doThrow(db).when(stubService).delete(anyLong());

    assertThatThrownBy(() -> controller.delete(1L))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("8: optimistic lock conflict is mapped to 409 INQUIRY_DELETE_CONFLICT")
  void optimisticConflictMappedTo409() {
    InquiryService stubService = mock(InquiryService.class);
    InquiryController controller =
        new InquiryController(stubService, mock(InquiryRepository.class));
    doThrow(new ObjectOptimisticLockingFailureException(Inquiry.class, 1L))
        .when(stubService)
        .delete(anyLong());

    assertThatThrownBy(() -> controller.delete(1L))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> {
              ResponseStatusException rse = (ResponseStatusException) e;
              assertThat(rse.getStatusCode().value()).isEqualTo(409);
              assertThat(rse.getReason()).isEqualTo("INQUIRY_DELETE_CONFLICT");
            });
  }

  // ------------------------------------------------------------------ concurrency

  @Test
  @DisplayName("9: two concurrent deletes of the same row: one 200, one 404, no 500")
  void concurrentDeletesAreSafe() throws Exception {
    Inquiry row = seed();
    int threads = 2;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return mockMvc
                      .perform(delete("/api/inquiries/{id}", row.id))
                      .andReturn()
                      .getResponse()
                      .getStatus();
                }));
      }
      start.countDown();
      List<Integer> codes = new ArrayList<>();
      for (Future<Integer> f : futures) {
        codes.add(f.get(15, TimeUnit.SECONDS));
      }
      assertThat(codes).containsExactlyInAnyOrder(200, 404);
    } finally {
      pool.shutdownNow();
      createdIds.remove(row.id);
    }
  }

  @Test
  @DisplayName("10: AI begin commits PROCESSING before HTTP; DELETE in that window returns 409")
  void deleteDuringAiHttpWindowBlockedByProcessing() throws Exception {
    // A create() call: begin commits PROCESSING, then the stub HTTP call is gated.
    handler.enterGate = new CountDownLatch(1);
    handler.releaseGate = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> analysis =
          pool.submit(
              () -> {
                try {
                  service.create(
                      Map.of("customer_email", EMAIL, "subject", SUBJECT, "body", BODY),
                      "t74-gate-" + UUID.randomUUID());
                } catch (RuntimeException ignored) {
                  // HTTP may be cut short by the test timeout; the PROCESSING row is what matters.
                }
              });
      assertThat(handler.enterGate.await(10, TimeUnit.SECONDS)).isTrue();

      // Find the inquiry the gated create persisted (PROCESSING history exists).
      Long id =
          jdbc.queryForObject(
              "SELECT inquiry_id FROM inquiry_analysis WHERE status = 'PROCESSING' ORDER BY id DESC LIMIT 1",
              Long.class);
      assertThat(id).isNotNull();
      track(id);

      mockMvc
          .perform(delete("/api/inquiries/{id}", id))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.message").value("INQUIRY_ANALYSIS_IN_PROGRESS"));

      assertThat(inquiries.findById(id)).isPresent();
      assertThat(countAnalysis(id)).isEqualTo(1);
      handler.releaseGate.countDown();
      analysis.get(15, TimeUnit.SECONDS);
    } finally {
      handler.releaseGate.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("10b: deleting first then reanalyzing the deleted id returns 404, no orphan history")
  void reanalyzeAfterDeleteReturns404() throws Exception {
    Inquiry row = seed();
    mockMvc.perform(delete("/api/inquiries/{id}", row.id)).andExpect(status().isOk());
    createdIds.remove(row.id);

    assertThatThrownBy(() -> service.reanalyze(row.id))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e ->
                assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND));
    assertThat(inquiries.findById(row.id)).isEmpty();
    assertThat(countAnalysis(row.id)).isZero();
  }

  @Test
  @DisplayName("11: manual write vs delete: at most one wins, no orphan history")
  void manualWriteVsDelete() throws Exception {
    int rounds = 4;
    for (int r = 0; r < rounds; r++) {
      Inquiry row = seed();
      ExecutorService pool = Executors.newFixedThreadPool(2);
      CountDownLatch start = new CountDownLatch(1);
      try {
        Future<Integer> deleteCode =
            pool.submit(
                () -> {
                  start.await();
                  return mockMvc
                      .perform(delete("/api/inquiries/{id}", row.id))
                      .andReturn()
                      .getResponse()
                      .getStatus();
                });
        Future<Integer> manualCode =
            pool.submit(
                () -> {
                  start.await();
                  try {
                    service.applyManualHandling(
                        row.id,
                        new InquiryHandlingUpdateRequest(
                            "REFUND", null, null, "race-" + UUID.randomUUID()));
                    return 200;
                  } catch (ResponseStatusException e) {
                    return e.getStatusCode().value();
                  }
                });
        start.countDown();
        int d = deleteCode.get(15, TimeUnit.SECONDS);
        int m = manualCode.get(15, TimeUnit.SECONDS);

        assertThat(d).isIn(200, 409);
        assertThat(m).isIn(200, 409);
        assertThat(d == 200 && m == 200).isFalse();
        if (inquiries.findById(row.id).isEmpty()) {
          assertThat(countHandling(row.id)).isZero();
        } else {
          assertThat(countHandling(row.id)).isLessThanOrEqualTo(1);
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  // ------------------------------------------------------------------ helpers

  private void track(long id) {
    createdIds.add(id);
  }

  static String aiJson(String category, String priority, boolean review) {
    return """
        {"category":"%s","priority":"%s","confidence":0.9,
         "needs_human_review":%b,"suggested_reply":"We will check.",
         "analysis_source":"AI","error_message":null,"analysis_reason":null}
        """
        .formatted(category, priority, review);
  }

  record StubResponse(int status, String body, int sleepMs) {}

  static class DeleteStubHandler implements HttpHandler {
    volatile StubResponse defaultResponse = new StubResponse(200, "{}", 0);
    volatile CountDownLatch enterGate;
    volatile CountDownLatch releaseGate;
    final AtomicInteger calls = new AtomicInteger();

    void reset() {
      calls.set(0);
      enterGate = null;
      releaseGate = null;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      calls.incrementAndGet();
      exchange.getRequestBody().readAllBytes();
      CountDownLatch entered = enterGate;
      CountDownLatch release = releaseGate;
      if (entered != null && release != null) {
        entered.countDown();
        try {
          if (!release.await(10, TimeUnit.SECONDS)) {
            throw new IOException("gate timeout");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
      StubResponse response = defaultResponse;
      byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(response.status(), bytes.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    }
  }
}
