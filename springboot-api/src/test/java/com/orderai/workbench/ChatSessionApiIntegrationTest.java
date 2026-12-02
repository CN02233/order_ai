package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.entity.ChatMessage;
import com.orderai.workbench.entity.Customer;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.repository.ChatMessageRepository;
import com.orderai.workbench.repository.ChatSessionRepository;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.repository.OrderRepository;
import com.orderai.workbench.service.ChatSessionService;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** EN: T9-2 HTTP integration tests on real H2. 中文：T9-2 在真实 H2 上的 HTTP 集成测试。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:orderai_t9_api;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
    })
class ChatSessionApiIntegrationTest {
  private static final String EMAIL = "t9.api@example.com";
  private static final String OTHER_EMAIL = "t9.other@example.com";

  @Autowired MockMvc mvc;

  @Autowired ObjectMapper objectMapper;

  @Autowired ChatSessionService service;

  @Autowired CustomerRepository customers;

  @Autowired OrderRepository orders;

  @Autowired InquiryRepository inquiries;

  @Autowired ChatMessageRepository messages;

  @Autowired ChatSessionRepository sessions;

  @Autowired InquiryHandlingRecordRepository handlingRecords;

  private Long ownedOrderId;
  private Long otherOrderId;

  @BeforeEach
  void seed() {
    handlingRecords.deleteAll();
    messages.deleteAll();
    sessions.deleteAll();
    inquiries.deleteAll();
    orders.deleteAll();
    customers.deleteAll();

    Customer owner =
        customers
            .findByEmailIgnoreCase(EMAIL)
            .orElseGet(() -> customers.saveAndFlush(new Customer(EMAIL, "T9 Owner")));
    Customer other =
        customers
            .findByEmailIgnoreCase(OTHER_EMAIL)
            .orElseGet(() -> customers.saveAndFlush(new Customer(OTHER_EMAIL, "T9 Other")));

    ownedOrderId = seedOrder("T9-ORD-1", owner.id, "SHIPPED");
    otherOrderId = seedOrder("T9-ORD-2", other.id, "PROCESSING");
  }

  private Long seedOrder(String number, Long customerId, String status) {
    return orders
        .findByOrderNumber(number)
        .map(order -> order.id)
        .orElseGet(
            () -> {
              OrderEntity order = new OrderEntity();
              order.orderNumber = number;
              order.customerId = customerId;
              order.status = status;
              order.totalAmount = BigDecimal.TEN;
              return orders.saveAndFlush(order).id;
            });
  }

  private long createSession(String email, Long orderId) throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("customer_email", email);
    body.put("title", "T9 API chat");
    if (orderId != null) {
      body.put("order_id", orderId);
    }
    MvcResult result =
        mvc.perform(
                post("/api/chat/sessions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("ACTIVE"))
            .andReturn();
    JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
    return root.path("data").path("id").asLong();
  }

  @Test
  @DisplayName("Create unlinked session and bridge it to a PENDING legacy inquiry")
  void createUnlinkedSession() throws Exception {
    long id = createSession(EMAIL, null);

    mvc.perform(get("/api/chat/sessions/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.customer_email").value(EMAIL))
        .andExpect(jsonPath("$.data.status").value("ACTIVE"))
        .andExpect(jsonPath("$.data.order_id").doesNotExist())
        .andExpect(jsonPath("$.data.inquiry_id").isNumber());

    JsonNode detail =
        objectMapper.readTree(
            mvc.perform(get("/api/chat/sessions/{id}", id))
                .andReturn()
                .getResponse()
                .getContentAsString());
    Inquiry inquiry =
        inquiries.findById(detail.path("data").path("inquiry_id").asLong()).orElseThrow();
    assertThat(inquiry.status).isEqualTo("PENDING");
    assertThat(inquiry.analysisStatus).isEqualTo("PENDING");
    assertThat(inquiry.orderId).isNull();
  }

  @Test
  @DisplayName("Create linked session persists real order link")
  void createLinkedSession() throws Exception {
    long id = createSession(EMAIL, ownedOrderId);

    mvc.perform(get("/api/chat/sessions/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_id").value(ownedOrderId))
        .andExpect(jsonPath("$.data.order_number").value("T9-ORD-1"));
  }

  @Test
  @DisplayName("Missing and foreign orders are rejected without creating a session")
  void rejectInvalidOrderLinks() throws Exception {
    Map<String, Object> missing = new HashMap<>();
    missing.put("customer_email", EMAIL);
    missing.put("order_id", 999999L);
    mvc.perform(
            post("/api/chat/sessions")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(missing)))
        .andExpect(status().isBadRequest());

    Map<String, Object> foreign = new HashMap<>();
    foreign.put("customer_email", EMAIL);
    foreign.put("order_id", otherOrderId);
    mvc.perform(
            post("/api/chat/sessions")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(foreign)))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("List and get sessions by email are case-insensitive")
  void listSessions() throws Exception {
    long first = createSession(EMAIL, null);
    long second = createSession(EMAIL, ownedOrderId);

    mvc.perform(get("/api/chat/sessions").param("customer_email", EMAIL.toUpperCase()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(2));

    mvc.perform(get("/api/chat/sessions/{id}", second))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.id").value(second));
    assertThat(first).isNotEqualTo(second);
  }

  @Test
  @DisplayName("Agent list spans all customers, ranks WAITING_HUMAN first and filters by status")
  void agentListAcrossCustomers() throws Exception {
    long active = createSession(EMAIL, null);
    long waiting = createSession(OTHER_EMAIL, null);
    mvc.perform(post("/api/chat/sessions/{id}/handoff", waiting)).andExpect(status().isOk());

    // EN: No email required — the workbench sees sessions from every customer.
    // 中文：无需邮箱——客服端可看到所有客户的会话。
    String all =
        mvc.perform(get("/api/chat/sessions/agent"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content.length()").value(2))
            .andExpect(jsonPath("$.data.content[0].status").value("WAITING_HUMAN"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    JsonNode allRoot = objectMapper.readTree(all);
    assertThat(allRoot.path("data").path("content").get(0).path("id").asLong()).isEqualTo(waiting);
    assertThat(allRoot.path("data").path("content").get(1).path("id").asLong()).isEqualTo(active);

    // EN: Status filter is validated and applied server-side.
    // 中文：状态筛选在服务端校验并执行。
    mvc.perform(get("/api/chat/sessions/agent").param("status", "WAITING_HUMAN"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(1))
        .andExpect(jsonPath("$.data.content[0].id").value(waiting));
    mvc.perform(get("/api/chat/sessions/agent").param("status", "ACTIVE"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(1))
        .andExpect(jsonPath("$.data.content[0].id").value(active));

    mvc.perform(get("/api/chat/sessions/agent").param("status", "BOGUS"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("Messages persist in order; failed AI reply never pretends success")
  void messagesPersistInOrder() throws Exception {
    long id = createSession(EMAIL, null);

    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Where is my order?\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.sender_type").value("CUSTOMER"))
        .andExpect(jsonPath("$.data.processing_status").value("SUCCESS"));
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"And this is a second question.\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.sequence").value(2));

    service.appendAiSuccess(id, "Checking now.", null);
    service.appendAiFailure(id, "AI_UNAVAILABLE");

    mvc.perform(get("/api/chat/sessions/{id}/messages", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(4))
        .andExpect(jsonPath("$.data.content[0].sender_type").value("CUSTOMER"))
        .andExpect(jsonPath("$.data.content[3].sender_type").value("AI"))
        .andExpect(jsonPath("$.data.content[3].processing_status").value("FAILED"))
        .andExpect(jsonPath("$.data.content[3].error_code").value("AI_UNAVAILABLE"));

    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .extracting(message -> message.sequence)
        .containsExactly(1L, 2L, 3L, 4L);
  }

  @Test
  @DisplayName("Order link can be replaced and cleared without rewriting history")
  void replaceAndClearOrderLink() throws Exception {
    long id = createSession(EMAIL, null);
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"hello\"}"))
        .andExpect(status().isOk());

    mvc.perform(
            patch("/api/chat/sessions/{id}/order", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"order_id\":" + ownedOrderId + "}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_number").value("T9-ORD-1"));

    mvc.perform(
            patch("/api/chat/sessions/{id}/order", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"order_id\":null}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_id").doesNotExist());

    mvc.perform(get("/api/chat/sessions/{id}/messages", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(1));
  }

  @Test
  @DisplayName("Handoff, human reply and AI resume keep status and history consistent")
  void handoffHumanReplyAndResume() throws Exception {
    long id = createSession(EMAIL, null);
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"I need a human\"}"))
        .andExpect(status().isOk());

    mvc.perform(
            post("/api/chat/sessions/{id}/handoff", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"customer request\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("WAITING_HUMAN"));

    mvc.perform(
            post("/api/chat/sessions/{id}/human-messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Hello, I am a human agent.\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.sender_type").value("HUMAN"));

    mvc.perform(post("/api/chat/sessions/{id}/resume-ai", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("ACTIVE"));

    mvc.perform(get("/api/chat/sessions/{id}/messages", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(4));

    JsonNode detail =
        objectMapper.readTree(
            mvc.perform(get("/api/chat/sessions/{id}", id))
                .andReturn()
                .getResponse()
                .getContentAsString());
    long inquiryId = detail.path("data").path("inquiry_id").asLong();
    assertThat(handlingRecords.findByInquiry_IdOrderByCreatedAtAsc(inquiryId))
        .extracting(record -> record.actionType)
        .contains("ASSIGN", "REPLY_DRAFT");
    assertThat(inquiries.findById(inquiryId).orElseThrow().status).isEqualTo("IN_PROGRESS");
  }

  @Test
  @DisplayName("Resolve keeps history, order link and inquiry; repeated resolve is a no-op")
  void resolveWaitingSessionPreservesContext() throws Exception {
    long id = createSession(EMAIL, ownedOrderId);
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Please help with my order\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/chat/sessions/{id}/handoff", id)).andExpect(status().isOk());

    int beforeMessages = messages.findBySessionIdOrderBySequenceAsc(id).size();
    JsonNode detail =
        objectMapper.readTree(
            mvc.perform(get("/api/chat/sessions/{id}", id))
                .andReturn()
                .getResponse()
                .getContentAsString());
    long inquiryId = detail.path("data").path("inquiry_id").asLong();

    mvc.perform(post("/api/chat/sessions/{id}/resolve", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("RESOLVED"));

    // EN: A second resolve must not create another status message or overwrite context.
    // 中文：再次解决不应产生新的状态消息，也不应覆盖已有上下文。
    mvc.perform(post("/api/chat/sessions/{id}/resolve", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("RESOLVED"));

    assertThat(messages.findBySessionIdOrderBySequenceAsc(id)).hasSize(beforeMessages + 1);
    mvc.perform(get("/api/chat/sessions/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.order_id").value(ownedOrderId))
        .andExpect(jsonPath("$.data.order_number").value("T9-ORD-1"))
        .andExpect(jsonPath("$.data.inquiry_id").value(inquiryId));
    assertThat(inquiries.findById(inquiryId).orElseThrow().status).isEqualTo("IN_PROGRESS");
    assertThat(handlingRecords.findByInquiry_IdOrderByCreatedAtAsc(inquiryId))
        .extracting(record -> record.actionType)
        .containsExactly("ASSIGN");

    mvc.perform(get("/api/chat/sessions/agent").param("status", "RESOLVED"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content.length()").value(1))
        .andExpect(jsonPath("$.data.content[0].id").value(id));
  }

  @Test
  @DisplayName("RESOLVED can resume AI but rejects further human replies")
  void resolvedSessionCanResumeAiAndRejectsHumanReply() throws Exception {
    long id = createSession(EMAIL, null);
    mvc.perform(post("/api/chat/sessions/{id}/handoff", id)).andExpect(status().isOk());
    mvc.perform(post("/api/chat/sessions/{id}/resolve", id)).andExpect(status().isOk());

    mvc.perform(
            post("/api/chat/sessions/{id}/human-messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"too late\"}"))
        .andExpect(status().isConflict());
    assertThat(messages.findBySessionIdOrderBySequenceAsc(id))
        .noneMatch(message -> "HUMAN".equals(message.senderType));

    mvc.perform(post("/api/chat/sessions/{id}/resume-ai", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("ACTIVE"));
  }

  @Test
  @DisplayName("CLOSED sessions cannot be marked resolved")
  void closedSessionCannotBeResolved() throws Exception {
    long id = createSession(EMAIL, null);
    sessions
        .findById(id)
        .ifPresent(
            session -> {
              session.status = "CLOSED";
              sessions.saveAndFlush(session);
            });

    mvc.perform(post("/api/chat/sessions/{id}/resolve", id)).andExpect(status().isConflict());
    mvc.perform(get("/api/chat/sessions/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("CLOSED"));
  }

  @Test
  @DisplayName("Invalid email and blank message are rejected")
  void rejectInvalidInput() throws Exception {
    Map<String, Object> invalid = new HashMap<>();
    invalid.put("customer_email", "not-an-email");
    mvc.perform(
            post("/api/chat/sessions")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(invalid)))
        .andExpect(status().isBadRequest());

    long id = createSession(EMAIL, null);
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"   \"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("A direct human reply is rejected while the session is still AI-owned")
  void rejectHumanReplyBeforeHandoff() throws Exception {
    long id = createSession(EMAIL, null);
    mvc.perform(
            post("/api/chat/sessions/{id}/messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"customer question\"}"))
        .andExpect(status().isOk());
    mvc.perform(
            post("/api/chat/sessions/{id}/human-messages", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"too early\"}"))
        .andExpect(status().isConflict());

    ChatMessage last = messages.findTopBySessionIdOrderBySequenceDesc(id).orElseThrow();
    assertThat(last.senderType).isNotEqualTo("HUMAN");
  }
}
