package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.orderai.workbench.entity.ChatMessage;
import com.orderai.workbench.entity.ChatSession;
import com.orderai.workbench.entity.Customer;
import com.orderai.workbench.entity.InquiryAnalysis;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.entity.Product;
import com.orderai.workbench.repository.ChatMessageRepository;
import com.orderai.workbench.repository.ChatSessionRepository;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.InquiryAnalysisRepository;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.repository.OrderRepository;
import com.orderai.workbench.repository.ProductRepository;
import com.orderai.workbench.service.ChatSessionService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** EN: T9-4 SSE proxy tests with a local stubbed Python stream. 中文：T9-4 使用本地 Python SSE 桩的代理测试。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:orderai_t9_sse;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
    })
class ChatStreamIntegrationTest {
  private static final String EMAIL = "t9.sse@example.com";
  private static final HttpServer SERVER;
  private static final AtomicInteger CALLS = new AtomicInteger();
  private static volatile String lastRequestBody;
  private static volatile String responsePayload;

  private static final String SUCCESS_PAYLOAD =
      """
      event: status
      data: {"status":"thinking"}

      event: delta
      data: {"content":"Checking"}

      event: delta
      data: {"content":" now."}

      event: done
      data: {"content":"Checking now.","analysis":{"category":"ORDER_QUERY","priority":"LOW","confidence":0.9,"needs_human_review":false,"suggested_reply":"","analysis_source":"AI","error_message":null}}

      """;

  private static final String ERROR_PAYLOAD =
      """
      event: error
      data: {"code":"LLM is not configured","message":"AI service is not configured. Please try again later."}

      """;

  static {
    try {
      SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      SERVER.createContext(
          "/chat/stream",
          exchange -> {
            CALLS.incrementAndGet();
            lastRequestBody =
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = responsePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
          });
      SERVER.start();
    } catch (IOException error) {
      throw new IllegalStateException(error);
    }
  }

  @DynamicPropertySource
  static void configurePython(DynamicPropertyRegistry registry) {
    registry.add("app.ai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
  }

  @AfterAll
  static void stopServer() {
    SERVER.stop(0);
  }

  @Autowired MockMvc mvc;

  @Autowired ChatSessionService chatSessions;

  @Autowired ChatSessionRepository sessions;

  @Autowired ChatMessageRepository messages;

  @Autowired CustomerRepository customers;

  @Autowired OrderRepository orders;

  @Autowired ProductRepository products;

  @Autowired InquiryRepository inquiries;

  @Autowired InquiryAnalysisRepository analyses;

  @Autowired InquiryHandlingRecordRepository handlingRecords;

  @BeforeEach
  void seed() {
    CALLS.set(0);
    lastRequestBody = null;
    responsePayload = SUCCESS_PAYLOAD;

    handlingRecords.deleteAll();
    analyses.deleteAll();
    messages.deleteAll();
    sessions.deleteAll();
    inquiries.deleteAll();
    products.deleteAll();
    orders.deleteAll();
    customers.deleteAll();

    Customer customer = customers.saveAndFlush(new Customer(EMAIL, "T9 SSE Customer"));
    OrderEntity order = new OrderEntity();
    order.orderNumber = "ORD-T9-SSE";
    order.customerId = customer.id;
    order.status = "SHIPPED";
    order.trackingNumber = "TRACK-T9-SSE";
    order.totalAmount = new BigDecimal("25.98");
    orders.saveAndFlush(order);

    Product product = new Product();
    product.sku = "MUG-T9-SSE";
    product.name = "T9 SSE Mug";
    product.stock = 5;
    product.price = new BigDecimal("12.99");
    products.saveAndFlush(product);
  }

  private long createSession() {
    return chatSessions.create(EMAIL, "SSE chat", null).id();
  }

  private String stream(long sessionId, String content) throws Exception {
    MvcResult started =
        mvc.perform(
                post("/api/chat/sessions/{id}/messages/stream", sessionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"content\":\"" + content + "\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();
    MvcResult completed =
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn();
    return completed.getResponse().getContentAsString();
  }

  private String retry(long sessionId) throws Exception {
    MvcResult started =
        mvc.perform(post("/api/chat/sessions/{id}/messages/retry", sessionId))
            .andExpect(request().asyncStarted())
            .andReturn();
    MvcResult completed =
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn();
    return completed.getResponse().getContentAsString();
  }

  @Test
  @DisplayName("SSE streams deltas, persists the full reply and writes analysis history")
  void streamSuccess() throws Exception {
    long id = createSession();

    String body = stream(id, "Where is my order?");

    assertThat(body).contains("event:delta").contains("event:done").contains("Checking").contains(" now.");
    assertThat(CALLS.get()).isEqualTo(1);
    assertThat(lastRequestBody).contains("ORD-T9-SSE").contains("MUG-T9-SSE").contains(EMAIL);
    // EN: Python's ChatStreamRequest reads "orders"; "customer_orders" would be silently dropped.
    // 中文：Python 只读取 "orders"；写成 "customer_orders" 会被静默丢弃，真实订单传不到 LLM。
    assertThat(lastRequestBody).contains("\"orders\":[").doesNotContain("customer_orders");

    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .extracting(message -> message.senderType)
        .containsExactly("CUSTOMER", "AI");
    ChatMessage ai = messages.findTopBySessionIdOrderBySequenceDesc(id).orElseThrow();
    assertThat(ai.content).isEqualTo("Checking now.");
    assertThat(ai.processingStatus).isEqualTo("SUCCESS");
    assertThat(ai.analysisId).isNotNull();

    assertThat(sessions.findById(id).orElseThrow().analysisStatus).isEqualTo("SUCCESS");
    assertThat(analyses.count()).isEqualTo(1);
    InquiryAnalysis row = analyses.findAll().get(0);
    assertThat(row.status).isEqualTo("SUCCESS");
    assertThat(row.analysisSource).isEqualTo("AI");
  }

  @Test
  @DisplayName("Python error persists a FAILED AI message and keeps the customer message")
  void streamError() throws Exception {
    responsePayload = ERROR_PAYLOAD;
    long id = createSession();

    String body = stream(id, "Where is my order?");

    assertThat(body).contains("event:error").doesNotContain("event:done");
    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .extracting(message -> message.senderType)
        .containsExactly("CUSTOMER", "AI");
    ChatMessage ai = messages.findTopBySessionIdOrderBySequenceDesc(id).orElseThrow();
    assertThat(ai.processingStatus).isEqualTo("FAILED");
    assertThat(ai.errorCode).isEqualTo("AI_UNAVAILABLE");
    assertThat(ai.content).isEmpty();

    assertThat(sessions.findById(id).orElseThrow().analysisStatus).isEqualTo("FAILED");
    assertThat(analyses.findAll()).allSatisfy(row -> assertThat(row.status).isEqualTo("FAILED"));
  }

  @Test
  @DisplayName("Waiting-human session stores the customer message but never calls the AI")
  void waitingHumanSkipsAi() throws Exception {
    long id = createSession();
    chatSessions.handoff(id, "customer request");

    String body = stream(id, "I will wait for a human.");

    assertThat(body).contains("waiting_human");
    assertThat(CALLS.get()).isZero();
    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .extracting(message -> message.senderType)
        .containsExactly("SYSTEM", "CUSTOMER");
    assertThat(analyses.count()).isZero();
  }

  @Test
  @DisplayName("Retry regenerates the AI reply without duplicating the customer message")
  void retryDoesNotAppendCustomerMessage() throws Exception {
    responsePayload = ERROR_PAYLOAD;
    long id = createSession();
    stream(id, "Where is my order?");

    responsePayload = SUCCESS_PAYLOAD;
    String body = retry(id);

    assertThat(body).contains("event:done").doesNotContain("event:error");
    assertThat(CALLS.get()).isEqualTo(2);
    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .extracting(message -> message.senderType)
        .containsExactly("CUSTOMER", "AI", "AI");
    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .filteredOn(message -> "CUSTOMER".equals(message.senderType))
        .hasSize(1);
    assertThat(lastRequestBody).doesNotContain("\"content\":\"\"");
  }

  @Test
  @DisplayName("Client disconnect during JSON parsing still persists the analysis failure")
  void malformedPythonEventIsHandledSafely() throws Exception {
    responsePayload =
        """
        event: done
        data: not-json

        """;
    long id = createSession();

    String body = stream(id, "Where is my order?");

    assertThat(body).contains("event:error");
    ChatMessage ai = messages.findTopBySessionIdOrderBySequenceDesc(id).orElseThrow();
    assertThat(ai.processingStatus).isEqualTo("FAILED");
    assertThat(sessions.findById(id).orElseThrow().analysisStatus).isEqualTo("FAILED");
  }
}
