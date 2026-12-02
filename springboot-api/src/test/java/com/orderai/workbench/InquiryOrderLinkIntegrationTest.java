package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.dto.request.InquiryHandlingUpdateRequest;
import com.orderai.workbench.dto.request.OrderItemCreateRequest;
import com.orderai.workbench.dto.request.OrderRequest;
import com.orderai.workbench.entity.Customer;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.entity.Product;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.repository.OrderRepository;
import com.orderai.workbench.repository.ProductRepository;
import com.orderai.workbench.service.InquiryService;
import com.orderai.workbench.service.OrderService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

/**
 * EN: T8-1 integration tests for the optional inquiry-to-order link. Real H2 database, real
 * services, MockMvc HTTP endpoints; only the Python analysis endpoint is stubbed. 中文：T8-1 可选咨询订单关联
 * 集成测试。真实 H2 数据库、真实 Service、MockMvc HTTP 端点；仅桩化 Python 分析端点。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:orderai_t8;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
    })
class InquiryOrderLinkIntegrationTest {
  static final String EMAIL = "t8.customer@example.com";
  static final String OTHER_EMAIL = "t8.other@example.com";
  static final String SUBJECT = "T8 order link subject";
  static final String BODY = "T8 order link body";
  static final String AI_JSON =
      "{\"category\":\"ORDER_QUERY\",\"priority\":\"HIGH\",\"confidence\":0.9,"
          + "\"needs_human_review\":false,\"suggested_reply\":\"reply\","
          + "\"analysis_source\":\"AI\",\"error_message\":null}";

  static HttpServer server;

  @DynamicPropertySource
  static void configureStub(DynamicPropertyRegistry registry) throws IOException {
    if (server == null) {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/analyze-inquiry", InquiryOrderLinkIntegrationTest::answer);
      server.setExecutor(Executors.newCachedThreadPool());
      server.start();
    }
    registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
  }

  static void answer(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    byte[] body = AI_JSON.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }

  @AfterAll
  static void stopStub() {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  @Autowired InquiryService service;
  @Autowired OrderService orderService;
  @Autowired InquiryRepository inquiries;
  @Autowired OrderRepository orders;
  @Autowired CustomerRepository customers;
  @Autowired ProductRepository products;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mockMvc;
  @Autowired ObjectMapper objectMapper;

  private final java.util.List<Long> createdIds = new java.util.ArrayList<>();

  @BeforeEach
  void seed() {
    orders.deleteAllInBatch();
    products.deleteAllInBatch();
    customers.deleteAllInBatch();
    customers.saveAndFlush(new Customer(EMAIL, "T8 Customer"));
    customers.saveAndFlush(new Customer(OTHER_EMAIL, "T8 Other"));
    Product product = new Product();
    product.sku = "T8-SKU";
    product.name = "T8 Product";
    product.stock = 100;
    product.price = java.math.BigDecimal.ONE;
    products.saveAndFlush(product);
  }

  @AfterEach
  void cleanUp() {
    for (Long id : createdIds) {
      jdbc.update("DELETE FROM inquiry_handling_record WHERE inquiry_id = ?", id);
      jdbc.update("DELETE FROM inquiry_analysis WHERE inquiry_id = ?", id);
      jdbc.update("DELETE FROM inquiries WHERE id = ?", id);
    }
    createdIds.clear();
  }

  private OrderEntity seedOrder(String number, String ownerEmail) {
    Customer owner = customers.findByEmailIgnoreCase(ownerEmail).orElseThrow();
    OrderRequest request =
        new OrderRequest(
            number, owner.id, null, null, List.of(new OrderItemCreateRequest("T8-SKU", 1)));
    orderService.create(request);
    return orders.findByOrderNumber(number).orElseThrow();
  }

  private String createBody(String email, Long orderId) throws Exception {
    StringBuilder json = new StringBuilder();
    json.append("{\"customer_email\":\"")
        .append(email)
        .append("\",\"subject\":\"")
        .append(SUBJECT)
        .append("\",\"body\":\"")
        .append(BODY)
        .append("\"");
    if (orderId != null) {
      json.append(",\"order_id\":").append(orderId);
    }
    return json.append("}").toString();
  }

  private long createViaHttp(String email, Long orderId, String key) throws Exception {
    String response =
        mockMvc
            .perform(
                post("/api/inquiries")
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(createBody(email, orderId)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    long id = objectMapper.readTree(response).path("data").path("id").asLong();
    createdIds.add(id);
    return id;
  }

  @Test
  @DisplayName("Create without an order succeeds and leaves order link NULL")
  void createWithoutOrder() throws Exception {
    long id = createViaHttp(EMAIL, null, "t8-no-order-" + UUID.randomUUID());
    Inquiry row = inquiries.findById(id).orElseThrow();
    assertThat(row.orderId).isNull();
    assertThat(row.orderNumber).isNull();
    assertThat(row.status).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("Create with a valid owned order persists the real order link and number")
  void createWithOwnedOrder() throws Exception {
    OrderEntity order = seedOrder("ORD-T8-OWNED", EMAIL);
    long id = createViaHttp(EMAIL, order.id, "t8-owned-" + UUID.randomUUID());
    Inquiry row = inquiries.findById(id).orElseThrow();
    assertThat(row.orderId).isEqualTo(order.id);
    assertThat(row.orderNumber).isEqualTo(order.orderNumber);
  }

  @Test
  @DisplayName("Create with a non-existent order is rejected with 400 and writes nothing")
  void createWithMissingOrder() throws Exception {
    long before = inquiries.count();
    mockMvc
        .perform(
            post("/api/inquiries")
                .header("Idempotency-Key", "t8-missing-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(EMAIL, 999_999L)))
        .andExpect(status().isBadRequest());
    assertThat(inquiries.count()).isEqualTo(before);
  }

  @Test
  @DisplayName("Create with an order owned by a different customer is rejected with 400")
  void createWithForeignOrder() throws Exception {
    OrderEntity foreign = seedOrder("ORD-T8-FOREIGN", OTHER_EMAIL);
    long before = inquiries.count();
    mockMvc
        .perform(
            post("/api/inquiries")
                .header("Idempotency-Key", "t8-foreign-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(EMAIL, foreign.id)))
        .andExpect(status().isBadRequest());
    assertThat(inquiries.count()).isEqualTo(before);
  }

  @Test
  @DisplayName("Detail response returns the linked order id and number")
  void detailReturnsOrderLink() throws Exception {
    OrderEntity order = seedOrder("ORD-T8-DETAIL", EMAIL);
    long id = createViaHttp(EMAIL, order.id, "t8-detail-" + UUID.randomUUID());
    mockMvc
        .perform(get("/api/inquiries/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_id").value(order.id))
        .andExpect(jsonPath("$.data.order_number").value(order.orderNumber));
  }

  @Test
  @DisplayName("Reanalyze preserves the order link")
  void reanalyzePreservesOrderLink() throws Exception {
    OrderEntity order = seedOrder("ORD-T8-REANALYZE", EMAIL);
    long id = createViaHttp(EMAIL, order.id, "t8-reanalyze-" + UUID.randomUUID());
    service.reanalyze(id);
    Inquiry row = inquiries.findById(id).orElseThrow();
    assertThat(row.orderId).isEqualTo(order.id);
    assertThat(row.orderNumber).isEqualTo(order.orderNumber);
  }

  @Test
  @DisplayName("Status transition preserves the order link")
  void statusTransitionPreservesOrderLink() throws Exception {
    OrderEntity order = seedOrder("ORD-T8-STATUS", EMAIL);
    long id = createViaHttp(EMAIL, order.id, "t8-status-" + UUID.randomUUID());

    service.changeStatus(id, "IN_PROGRESS");

    Inquiry row = inquiries.findById(id).orElseThrow();
    assertThat(row.status).isEqualTo("IN_PROGRESS");
    assertThat(row.orderId).isEqualTo(order.id);
    assertThat(row.orderNumber).isEqualTo(order.orderNumber);
  }

  @Test
  @DisplayName("Manual handling preserves the order link")
  void manualHandlingPreservesOrderLink() throws Exception {
    OrderEntity order = seedOrder("ORD-T8-HANDLING", EMAIL);
    long id = createViaHttp(EMAIL, order.id, "t8-handling-" + UUID.randomUUID());

    service.applyManualHandling(
        id, new InquiryHandlingUpdateRequest(null, "HIGH", "t8-agent", "handled"));

    Inquiry row = inquiries.findById(id).orElseThrow();
    assertThat(row.priority).isEqualTo("HIGH");
    assertThat(row.orderId).isEqualTo(order.id);
    assertThat(row.orderNumber).isEqualTo(order.orderNumber);
  }

  @Test
  @DisplayName("Historical unlinked inquiry stays queryable and processable")
  void historicalUnlinkedStaysProcessable() throws Exception {
    Inquiry newRow = new Inquiry("t8-hist-" + UUID.randomUUID(), EMAIL, SUBJECT, BODY, null);
    Inquiry historical = inquiries.saveAndFlush(newRow);
    createdIds.add(historical.id);
    mockMvc
        .perform(get("/api/inquiries/{id}", historical.id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_id").doesNotExist());
    // A historical row with NULL status still cannot transition (existing rule unchanged).
    assertThatThrownBy(() -> service.changeStatus(historical.id, "IN_PROGRESS"))
        .isInstanceOf(ResponseStatusException.class);
  }
}
