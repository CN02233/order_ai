package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.orderai.workbench.entity.ChatMessage;
import com.orderai.workbench.entity.ChatSession;
import com.orderai.workbench.repository.ChatMessageRepository;
import com.orderai.workbench.repository.ChatSessionRepository;
import jakarta.persistence.EntityManager;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/** EN: T9-1 entity/repository tests on the real test datasource. 中文：T9-1 在真实测试数据源上的实体与仓库测试。 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:orderai_t9_model;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
    })
@Transactional
class ChatModelIntegrationTest {

  @Autowired ChatSessionRepository sessions;

  @Autowired ChatMessageRepository messages;

  @Autowired EntityManager entityManager;

  private ChatSession newSession(String email) {
    ChatSession session = new ChatSession(email, "T9 chat", "ACTIVE");
    session.orderId = 42L;
    session.orderNumber = "ORD-T9-42";
    session.inquiryId = 900001L;
    return sessions.saveAndFlush(session);
  }

  @Test
  @DisplayName("Session persists with logical order and inquiry links")
  void sessionPersistsWithLogicalLinks() {
    ChatSession saved = newSession("t9-a@example.com");
    entityManager.clear();

    ChatSession reloaded = sessions.findById(saved.id).orElseThrow();
    assertThat(reloaded.customerEmail).isEqualTo("t9-a@example.com");
    assertThat(reloaded.title).isEqualTo("T9 chat");
    assertThat(reloaded.status).isEqualTo("ACTIVE");
    assertThat(reloaded.orderId).isEqualTo(42L);
    assertThat(reloaded.orderNumber).isEqualTo("ORD-T9-42");
    assertThat(reloaded.inquiryId).isEqualTo(900001L);
    assertThat(reloaded.version).isNotNull();
    assertThat(reloaded.createdAt).isNotNull();
    assertThat(reloaded.updatedAt).isNotNull();
  }

  @Test
  @DisplayName("Messages are append-only, ordered by sequence and unique per session")
  void messagesAreOrderedAndSequenceIsUnique() {
    ChatSession session = newSession("t9-b@example.com");
    messages.saveAndFlush(
        new ChatMessage(session.id, 1L, "CUSTOMER", "TEXT", "Where is my order?", "SUCCESS"));
    messages.saveAndFlush(
        new ChatMessage(session.id, 2L, "AI", "TEXT", "Let me check that.", "SUCCESS"));
    entityManager.clear();

    List<ChatMessage> history = messages.findBySessionIdOrderBySequenceAsc(session.id);
    assertThat(history).extracting(m -> m.sequence).containsExactly(1L, 2L);
    assertThat(history).extracting(m -> m.senderType).containsExactly("CUSTOMER", "AI");
    assertThat(messages.countBySessionId(session.id)).isEqualTo(2L);

    assertThatThrownBy(
            () ->
                messages.saveAndFlush(
                    new ChatMessage(session.id, 1L, "AI", "TEXT", "duplicate", "SUCCESS")))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("Failed AI message keeps its safe error code without pretending success")
  void failedAiMessageKeepsErrorCode() {
    ChatSession session = newSession("t9-c@example.com");
    ChatMessage failed =
        messages.saveAndFlush(new ChatMessage(session.id, 1L, "AI", "ERROR", "", "FAILED"));
    failed.errorCode = "AI_UNAVAILABLE";
    messages.flush();
    entityManager.clear();

    ChatMessage reloaded = messages.findById(failed.id).orElseThrow();
    assertThat(reloaded.processingStatus).isEqualTo("FAILED");
    assertThat(reloaded.errorCode).isEqualTo("AI_UNAVAILABLE");
    assertThat(reloaded.content).isEmpty();
  }

  @Test
  @DisplayName("Illegal session status and message sender are rejected by database constraints")
  void illegalEnumValuesAreRejected() {
    assertThatThrownBy(
            () ->
                sessions.saveAndFlush(new ChatSession("t9-d@example.com", "bad status", "UNKNOWN")))
        .isInstanceOf(DataIntegrityViolationException.class);
    entityManager.clear();

    ChatSession session = newSession("t9-e@example.com");
    assertThatThrownBy(
            () ->
                messages.saveAndFlush(
                    new ChatMessage(session.id, 1L, "ROBOT", "TEXT", "bad sender", "SUCCESS")))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @DisplayName("Customer email lookup is case-insensitive")
  void emailLookupIsCaseInsensitive() {
    newSession("T9-Lookup@Example.COM");
    entityManager.clear();

    assertThat(
            sessions.findByCustomerEmailIgnoreCaseOrderByLastMessageAtDesc("t9-lookup@example.com"))
        .extracting(s -> s.customerEmail)
        .containsExactly("T9-Lookup@Example.COM");
  }
}
