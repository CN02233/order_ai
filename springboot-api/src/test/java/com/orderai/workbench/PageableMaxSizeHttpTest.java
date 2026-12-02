package com.orderai.workbench;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryRepository;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * EN: T6-6 HTTP tests for the global pageable cap. Every controller that accepts a Pageable is
 * exercised through MockMvc, so the assertions cover the real resolver rather than a unit stub. The
 * repository can be empty: page metadata is present even for an empty page.
 *
 * <p>中文：T6-6 针对全局分页上限的 HTTP 测试。所有接收 Pageable 的 Controller 都经 MockMvc 实测，断言覆盖真实参数解析器而非
 * 单元测试桩。库表可以为空：空页同样返回分页元数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PageableMaxSizeHttpTest {

  private static final int MAX_PAGE_SIZE = 100;

  @Autowired MockMvc mockMvc;
  @Autowired InquiryRepository inquiries;

  private Long handlingInquiryId;

  @AfterEach
  void cleanUpOnlyRowsCreatedByThisTest() {
    if (handlingInquiryId != null) {
      inquiries.deleteById(handlingInquiryId);
      handlingInquiryId = null;
    }
  }

  /** EN: {path, existing default from @PageableDefault}. 中文：{路径，@PageableDefault 现有默认值}。 */
  static Stream<Arguments> pageableEndpoints() {
    return Stream.of(
        Arguments.of("/api/inquiries", 10),
        Arguments.of("/api/inquiries/{id}/handling-records", 20),
        Arguments.of("/api/orders", 10),
        Arguments.of("/api/refund-requests", 10),
        Arguments.of("/api/products", 10),
        Arguments.of("/api/shipments", 10));
  }

  private String resolve(String path) {
    if (!path.contains("{id}")) {
      return path;
    }
    if (handlingInquiryId == null) {
      Inquiry inquiry =
          new Inquiry(
              "pageable-" + UUID.randomUUID(), "customer@example.com", "subject", "body", "REFUND");
      handlingInquiryId = inquiries.saveAndFlush(inquiry).id;
    }
    return path.replace("{id}", String.valueOf(handlingInquiryId));
  }

  private void expectPageSize(String path, Integer requestedSize, int expectedSize)
      throws Exception {
    var request = get(resolve(path)).accept("application/json");
    if (requestedSize != null) {
      request = request.param("size", String.valueOf(requestedSize));
    }
    mockMvc
        .perform(request)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("success"))
        .andExpect(jsonPath("$.data.content").isArray())
        .andExpect(jsonPath("$.data.page.number").value(0))
        .andExpect(jsonPath("$.data.page.size").value(expectedSize));
  }

  @ParameterizedTest(name = "{0}: default size stays unchanged")
  @MethodSource("pageableEndpoints")
  @DisplayName(
      "EN: no size parameter keeps each endpoint's existing default; 中文：不传 size 保持各端点原有默认值")
  void defaultPageSizeIsUnchanged(String path, int defaultSize) throws Exception {
    expectPageSize(path, null, defaultSize);
  }

  @ParameterizedTest(name = "{0}: size={1} -> {2}")
  @MethodSource("sizes")
  @DisplayName(
      "EN: requested sizes are capped at 100 on every Pageable endpoint; 中文：所有 Pageable 端点请求大小均被限制到 100")
  void requestedPageSizeIsCapped(String path, int requested, int expected) throws Exception {
    expectPageSize(path, requested, expected);
  }

  static Stream<Arguments> sizes() {
    return Stream.of(
        Arguments.of("/api/inquiries", 1, 1),
        Arguments.of("/api/inquiries", 100, 100),
        Arguments.of("/api/inquiries", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/inquiries", 1000, MAX_PAGE_SIZE),
        Arguments.of("/api/inquiries/{id}/handling-records", 1, 1),
        Arguments.of("/api/inquiries/{id}/handling-records", 100, 100),
        Arguments.of("/api/inquiries/{id}/handling-records", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/inquiries/{id}/handling-records", 1000, MAX_PAGE_SIZE),
        Arguments.of("/api/orders", 1, 1),
        Arguments.of("/api/orders", 100, 100),
        Arguments.of("/api/orders", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/orders", 1000, MAX_PAGE_SIZE),
        Arguments.of("/api/refund-requests", 1, 1),
        Arguments.of("/api/refund-requests", 100, 100),
        Arguments.of("/api/refund-requests", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/refund-requests", 1000, MAX_PAGE_SIZE),
        Arguments.of("/api/products", 1, 1),
        Arguments.of("/api/products", 100, 100),
        Arguments.of("/api/products", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/products", 1000, MAX_PAGE_SIZE),
        Arguments.of("/api/shipments", 1, 1),
        Arguments.of("/api/shipments", 100, 100),
        Arguments.of("/api/shipments", 101, MAX_PAGE_SIZE),
        Arguments.of("/api/shipments", 1000, MAX_PAGE_SIZE));
  }
}
