package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.orderai.workbench.dto.request.InquiryHandlingUpdateRequest;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.service.InquiryService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/**
 * EN: REAL MySQL 8.0.46 / InnoDB concurrency verification for the restricted-delete contract.
 * Disabled by default; run explicitly with -Dt74.mysql.verify=true and a temporary MySQL on
 * 127.0.0.1:3307 (database t74_verify, root/no password). It deliberately targets a throwaway
 * schema, never the local order_ai business database or production.
 *
 * <p>中文：限制删除契约的真实 MySQL 8.0.46 / InnoDB 并发验证。默认禁用；用 -Dt74.mysql.verify=true 显式启用， 指向 127.0.0.1:3307
 * 的临时 MySQL（库 t74_verify，root/空密码）。刻意只操作一次性 schema， 绝不触碰本机 order_ai 业务库或生产环境。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@EnabledIfSystemProperty(named = "t74.mysql.verify", matches = "true")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:mysql://127.0.0.1:3307/t74_verify?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
      "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
      "spring.datasource.username=root",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=validate",
      "spring.sql.init.mode=never"
    })
class InquiryDeleteMysqlConcurrencyTest {
  private static final AtomicInteger SEQ = new AtomicInteger();

  @DynamicPropertySource
  static void stub(DynamicPropertyRegistry registry) {
    registry.add("app.ai.base-url", () -> "http://127.0.0.1:1");
  }

  @Autowired InquiryService service;
  @Autowired InquiryRepository inquiries;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mockMvc;

  private final List<Long> createdIds = new ArrayList<>();

  @BeforeEach
  void cleanBefore() {
    jdbc.update("DELETE FROM inquiry_handling_record");
    jdbc.update("DELETE FROM inquiry_analysis");
    jdbc.update("DELETE FROM inquiries");
  }

  @AfterEach
  void cleanAfter() {
    jdbc.update("DELETE FROM inquiry_handling_record");
    jdbc.update("DELETE FROM inquiry_analysis");
    jdbc.update("DELETE FROM inquiries");
  }

  private Inquiry seed() {
    String key = "t74-mysql-" + UUID.randomUUID() + "-" + SEQ.incrementAndGet();
    Inquiry i = new Inquiry(key, "a@b.com", "subject", "body", null);
    Inquiry saved = inquiries.saveAndFlush(i);
    createdIds.add(saved.id);
    return saved;
  }

  private void insertAnalysis(long id, int version, String status) {
    jdbc.update(
        "INSERT INTO inquiry_analysis (inquiry_id, version, status, created_at) VALUES (?, ?, ?, NOW())",
        id,
        version,
        status);
  }

  private long countHistory(String table, long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE inquiry_id = ?", Long.class, id);
  }

  @Test
  @DisplayName("MySQL-A: two concurrent DELETEs on a no-history row -> 200 + 404, no 500")
  void mysqlConcurrentDeletes() throws Exception {
    Inquiry row = seed();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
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
        codes.add(f.get(30, TimeUnit.SECONDS));
      }
      System.out.println(
          "MYSQL_A_RESULT codes="
              + codes
              + " rowStillExists="
              + inquiries.findById(row.id).isPresent());
      assertThat(codes).containsExactlyInAnyOrder(200, 404);
      assertThat(inquiries.findById(row.id)).isEmpty();
      assertThat(countHistory("inquiry_analysis", row.id)).isZero();
      assertThat(countHistory("inquiry_handling_record", row.id)).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("MySQL-B: manual write vs DELETE -> exactly one wins, no orphan history")
  void mysqlManualWriteVsDelete() throws Exception {
    int rounds = 5;
    for (int r = 0; r < rounds; r++) {
      final int round = r;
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
                            null, "HIGH", null, "mysql-race-" + round));
                    return 200;
                  } catch (ResponseStatusException e) {
                    return e.getStatusCode().value();
                  }
                });
        start.countDown();
        int d = deleteCode.get(30, TimeUnit.SECONDS);
        int m = manualCode.get(30, TimeUnit.SECONDS);
        System.out.println("MYSQL_B_RESULT round=" + round + " delete=" + d + " manual=" + m);
        assertThat(d).isIn(200, 409);
        assertThat(m).isIn(200, 409);
        assertThat(d == 200 && m == 200).isFalse();
        if (inquiries.findById(row.id).isEmpty()) {
          assertThat(countHistory("inquiry_handling_record", row.id)).isZero();
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  @Test
  @DisplayName("MySQL-C: PROCESSING history row blocks DELETE with 409 under concurrent insert")
  void mysqlProcessingBlocksDelete() throws Exception {
    Inquiry row = seed();
    // Simulate a committed begin(): PROCESSING history row exists.
    insertAnalysis(row.id, 1, "PROCESSING");
    int before = (int) countHistory("inquiry_analysis", row.id);

    int code =
        mockMvc
            .perform(delete("/api/inquiries/{id}", row.id))
            .andReturn()
            .getResponse()
            .getStatus();
    System.out.println("MYSQL_C_RESULT code=" + code + " historyBefore=" + before);
    assertThat(code).isEqualTo(HttpStatus.CONFLICT.value());
    assertThat(inquiries.findById(row.id)).isPresent();
    assertThat(countHistory("inquiry_analysis", row.id)).isEqualTo(before);
  }
}
