package com.orderai.workbench.service;

import com.orderai.workbench.dto.response.ChatMessageResponse;
import com.orderai.workbench.dto.response.ChatSessionResponse;
import com.orderai.workbench.dto.response.InquiryAnalysisResponse;
import com.orderai.workbench.entity.ChatMessage;
import com.orderai.workbench.entity.ChatSession;
import com.orderai.workbench.entity.Customer;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.entity.InquiryHandlingRecord;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.repository.ChatMessageRepository;
import com.orderai.workbench.repository.ChatSessionRepository;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.repository.OrderRepository;
import jakarta.persistence.criteria.Predicate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * EN: T9 session orchestration. It keeps message persistence separate from the LLM call so a failed
 * AI attempt never hides the customer's original message.
 *
 * <p>中文：T9 会话编排。消息持久化与 LLM 调用分离，确保 AI 失败时绝不隐藏客户原始消息。
 */
@Service
public class ChatSessionService {
  private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

  private static final String STATUS_ACTIVE = "ACTIVE";
  private static final String STATUS_WAITING_HUMAN = "WAITING_HUMAN";
  private static final String STATUS_RESOLVED = "RESOLVED";
  private static final String STATUS_CLOSED = "CLOSED";
  private static final Set<String> ALLOWED_SESSION_STATUSES =
      Set.of(STATUS_ACTIVE, STATUS_WAITING_HUMAN, STATUS_RESOLVED, STATUS_CLOSED);

  private static final String SENDER_CUSTOMER = "CUSTOMER";
  private static final String SENDER_AI = "AI";
  private static final String SENDER_HUMAN = "HUMAN";
  private static final String SENDER_SYSTEM = "SYSTEM";

  private static final String MESSAGE_TEXT = "TEXT";
  private static final String MESSAGE_ERROR = "ERROR";
  private static final String MESSAGE_STATUS = "STATUS";

  private static final String PROCESSING_SUCCESS = "SUCCESS";
  private static final String PROCESSING_FAILED = "FAILED";

  private static final String DEFAULT_TITLE = "New conversation";

  private final ChatSessionRepository sessions;
  private final ChatMessageRepository messages;
  private final InquiryRepository inquiries;
  private final InquiryHandlingRecordRepository handlingRecords;
  private final OrderRepository orders;
  private final CustomerRepository customers;

  public ChatSessionService(
      ChatSessionRepository sessions,
      ChatMessageRepository messages,
      InquiryRepository inquiries,
      InquiryHandlingRecordRepository handlingRecords,
      OrderRepository orders,
      CustomerRepository customers) {
    this.sessions = sessions;
    this.messages = messages;
    this.inquiries = inquiries;
    this.handlingRecords = handlingRecords;
    this.orders = orders;
    this.customers = customers;
  }

  @Transactional
  public ChatSessionResponse create(String rawEmail, String rawTitle, Long orderId) {
    String email = requireEmail(rawEmail);
    String title = normalizeTitle(rawTitle);
    OrderLink link = resolveOrderLink(email, orderId);

    Inquiry inquiry = new Inquiry("chat-session-" + UUID.randomUUID(), email, title, "", null);
    inquiry.status = "PENDING";
    inquiry.analysisStatus = "PENDING";
    if (link != null) {
      inquiry.orderId = link.orderId();
      inquiry.orderNumber = link.orderNumber();
    }
    Inquiry savedInquiry = inquiries.saveAndFlush(inquiry);

    ChatSession session = new ChatSession(email, title, STATUS_ACTIVE);
    if (link != null) {
      session.orderId = link.orderId();
      session.orderNumber = link.orderNumber();
    }
    session.inquiryId = savedInquiry.id;
    ChatSession saved = sessions.saveAndFlush(session);
    return toResponse(saved);
  }

  @Transactional(readOnly = true)
  public Page<ChatSessionResponse> list(String rawEmail, Pageable pageable) {
    String email = requireEmail(rawEmail);
    Pageable ordered =
        PageRequest.of(
            pageable.getPageNumber(),
            pageable.getPageSize(),
            Sort.by(Sort.Direction.DESC, "lastMessageAt", "id"));
    return sessions
        .findByCustomerEmailIgnoreCase(email, ordered)
        .map(session -> toResponse(session));
  }

  /**
   * EN: Agent-facing list across all customers. An optional status filter is validated against the
   *     four enum values; WAITING_HUMAN sessions are always ranked first so urgent work surfaces
   *     without trusting client-side sorting.
   * 中文：客服侧跨客户列表。可选状态筛选严格校验四个合法枚举；WAITING_HUMAN 会话永远排在最前，
   *     让待人工工作优先呈现，不依赖客户端排序。
   */
  @Transactional(readOnly = true)
  public Page<ChatSessionResponse> listForAgent(String rawStatus, Pageable pageable) {
    String status = normalizeStatus(rawStatus);
    Specification<ChatSession> spec =
        (root, query, builder) -> {
          List<Predicate> predicates = new ArrayList<>();
          if (status != null) {
            predicates.add(builder.equal(root.get("status"), status));
          }
          // EN: Only WAITING_HUMAN is bumped to the top; every other status follows by recency.
          //     Applied only to the row query, never the count query.
          // 中文：只把 WAITING_HUMAN 顶到最前，其余状态一律按最近活跃排序；仅用于行查询，不影响计数查询。
          if (!Long.class.equals(query.getResultType())) {
            var waitingFirst =
                builder
                    .selectCase()
                    .when(builder.equal(root.get("status"), STATUS_WAITING_HUMAN), builder.literal(0))
                    .otherwise(builder.literal(1));
            query.orderBy(
                builder.asc(waitingFirst),
                builder.desc(root.get("lastMessageAt")),
                builder.desc(root.get("id")));
          }
          return builder.and(predicates.toArray(new Predicate[0]));
        };
    // EN: No client sort is honored here: ordering is server-owned and fixed above.
    // 中文：这里不接受客户端排序：排序由服务端固定，规则如上。
    Pageable paged = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
    return sessions.findAll(spec, paged).map(session -> toResponse(session));
  }

  @Transactional(readOnly = true)
  public ChatSessionResponse get(long sessionId) {
    return toResponse(load(sessionId));
  }

  @Transactional(readOnly = true)
  public Page<ChatMessageResponse> listMessages(long sessionId, Pageable pageable) {
    load(sessionId);
    Pageable ordered =
        PageRequest.of(
            pageable.getPageNumber(), pageable.getPageSize(), Sort.by("sequence").ascending());
    return messages.findBySessionId(sessionId, ordered).map(ChatMessageResponse::from);
  }

  @Transactional
  public ChatSessionResponse updateOrder(long sessionId, Long orderId) {
    ChatSession session = loadForUpdate(sessionId);
    OrderLink link = resolveOrderLink(session.customerEmail, orderId);
    if (link == null) {
      session.orderId = null;
      session.orderNumber = null;
    } else {
      session.orderId = link.orderId();
      session.orderNumber = link.orderNumber();
    }
    applyOrderToInquiry(session, link);
    return toResponse(sessions.saveAndFlush(session));
  }

  @Transactional
  public ChatMessageResponse appendCustomerMessage(long sessionId, String rawContent) {
    String content = requireContent(rawContent);
    ChatSession session = loadForUpdate(sessionId);
    if (STATUS_CLOSED.equals(session.status)) {
      throw conflict("Session is closed");
    }

    ChatMessage message =
        append(session, SENDER_CUSTOMER, MESSAGE_TEXT, content, PROCESSING_SUCCESS, null, null);
    if (DEFAULT_TITLE.equals(session.title) || session.title == null || session.title.isBlank()) {
      session.title = preview(content, 80);
      sessions.saveAndFlush(session);
    }
    return ChatMessageResponse.from(message);
  }

  @Transactional
  public ChatMessageResponse appendAiSuccess(long sessionId, String content, Long analysisId) {
    ChatSession session = loadForUpdate(sessionId);
    ChatMessage message =
        append(session, SENDER_AI, MESSAGE_TEXT, content, PROCESSING_SUCCESS, null, analysisId);
    return ChatMessageResponse.from(message);
  }

  @Transactional
  public ChatMessageResponse appendAiFailure(long sessionId, String errorCode) {
    ChatSession session = loadForUpdate(sessionId);
    ChatMessage message =
        append(session, SENDER_AI, MESSAGE_ERROR, "", PROCESSING_FAILED, errorCode, null);
    return ChatMessageResponse.from(message);
  }

  @Transactional
  public ChatMessageResponse appendHumanMessage(
      long sessionId, String rawContent, String rawOperator) {
    String content = requireContent(rawContent);
    ChatSession session = loadForUpdate(sessionId);
    if (!STATUS_WAITING_HUMAN.equals(session.status)) {
      throw conflict("Session is not waiting for a human agent");
    }
    String operator = rawOperator == null || rawOperator.isBlank() ? null : rawOperator.trim();
    ChatMessage message =
        append(session, SENDER_HUMAN, MESSAGE_TEXT, content, PROCESSING_SUCCESS, null, null);

    Inquiry inquiry = loadInquiry(session);
    inquiry.handledBy = operator;
    inquiry.handledAt = LocalDateTime.now();
    writeHandling(inquiry, "REPLY_DRAFT", null, content, operator);
    inquiries.saveAndFlush(inquiry);
    return ChatMessageResponse.from(message);
  }

  @Transactional
  public ChatMessageResponse handoff(long sessionId, String rawReason) {
    ChatSession session = loadForUpdate(sessionId);
    if (STATUS_CLOSED.equals(session.status)) {
      throw conflict("Session is closed");
    }
    String reason = rawReason == null || rawReason.isBlank() ? null : rawReason.trim();
    if (!STATUS_WAITING_HUMAN.equals(session.status)) {
      session.status = STATUS_WAITING_HUMAN;
      sessions.saveAndFlush(session);
    }

    Inquiry inquiry = loadInquiry(session);
    inquiry.handledAt = LocalDateTime.now();
    if ("PENDING".equals(inquiry.status)) {
      inquiry.status = "IN_PROGRESS";
    }
    writeHandling(inquiry, "ASSIGN", null, reason, null);
    inquiries.saveAndFlush(inquiry);
    return ChatMessageResponse.from(
        append(
            session,
            SENDER_SYSTEM,
            MESSAGE_STATUS,
            "Transferred to human support.",
            PROCESSING_SUCCESS,
            null,
            null));
  }

  @Transactional
  public ChatMessageResponse resumeAi(long sessionId) {
    ChatSession session = loadForUpdate(sessionId);
    if (STATUS_ACTIVE.equals(session.status)) {
      return ChatMessageResponse.from(
          append(
              session,
              SENDER_SYSTEM,
              MESSAGE_STATUS,
              "AI service is active.",
              PROCESSING_SUCCESS,
              null,
              null));
    }
    if (STATUS_CLOSED.equals(session.status)) {
      throw conflict("Session is closed");
    }
    session.status = STATUS_ACTIVE;
    sessions.saveAndFlush(session);
    return ChatMessageResponse.from(
        append(
            session,
            SENDER_SYSTEM,
            MESSAGE_STATUS,
            "AI service resumed.",
            PROCESSING_SUCCESS,
            null,
            null));
  }

  /**
   * EN: Mark a human-owned session as resolved. Only WAITING_HUMAN can move forward; a repeated
   *     resolve is a no-op so retrying the click never duplicates status messages or history.
   *     Messages, the order link and the linked inquiry/records are left untouched.
   * 中文：把人工接管中的会话标记为已解决。仅 WAITING_HUMAN 可向前流转；重复解决为空操作，
   *     避免重复点击产生多余状态消息。消息历史、订单关联与关联咨询记录均保持不变。
   */
  @Transactional
  public ChatSessionResponse resolve(long sessionId) {
    ChatSession session = loadForUpdate(sessionId);
    if (STATUS_CLOSED.equals(session.status)) {
      throw conflict("Session is closed");
    }
    if (STATUS_RESOLVED.equals(session.status)) {
      return toResponse(session);
    }
    if (!STATUS_WAITING_HUMAN.equals(session.status)) {
      throw conflict("Session is not waiting for a human agent");
    }
    session.status = STATUS_RESOLVED;
    sessions.saveAndFlush(session);
    append(
        session,
        SENDER_SYSTEM,
        MESSAGE_STATUS,
        "Conversation marked as resolved.",
        PROCESSING_SUCCESS,
        null,
        null);
    return toResponse(session);
  }

  @Transactional
  public void applySuccessfulAnalysis(long sessionId, InquiryAnalysisResponse analysis) {
    ChatSession session = loadForUpdate(sessionId);
    session.analysisStatus = PROCESSING_SUCCESS;
    if (analysis != null) {
      session.category = analysis.category();
      session.priority = analysis.priority();
      session.categorySource = "AI";
      session.prioritySource = analysis.priority() == null ? null : "AI";
    }
    sessions.saveAndFlush(session);
  }

  @Transactional
  public void markAnalysisFailed(long sessionId) {
    ChatSession session = loadForUpdate(sessionId);
    session.analysisStatus = PROCESSING_FAILED;
    sessions.saveAndFlush(session);
  }

  private ChatMessage append(
      ChatSession session,
      String senderType,
      String messageType,
      String content,
      String processingStatus,
      String errorCode,
      Long analysisId) {
    long sequence = nextSequence(session.id);
    ChatMessage message =
        new ChatMessage(session.id, sequence, senderType, messageType, content, processingStatus);
    message.errorCode = errorCode;
    message.analysisId = analysisId;
    ChatMessage saved = messages.saveAndFlush(message);
    session.lastMessageAt = saved.createdAt;
    sessions.saveAndFlush(session);
    return saved;
  }

  private long nextSequence(long sessionId) {
    return messages
        .findTopBySessionIdOrderBySequenceDesc(sessionId)
        .map(m -> m.sequence + 1)
        .orElse(1L);
  }

  private ChatSession load(long sessionId) {
    return sessions
        .findById(sessionId)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat session not found"));
  }

  private ChatSession loadForUpdate(long sessionId) {
    return sessions
        .findByIdForUpdate(sessionId)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat session not found"));
  }

  private Inquiry loadInquiry(ChatSession session) {
    if (session.inquiryId == null) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Chat session has no linked inquiry");
    }
    return inquiries
        .findById(session.inquiryId)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "Linked inquiry not found"));
  }

  private void applyOrderToInquiry(ChatSession session, OrderLink link) {
    Inquiry inquiry = loadInquiry(session);
    if (link == null) {
      inquiry.orderId = null;
      inquiry.orderNumber = null;
    } else {
      inquiry.orderId = link.orderId();
      inquiry.orderNumber = link.orderNumber();
    }
    inquiries.saveAndFlush(inquiry);
  }

  private void writeHandling(
      Inquiry inquiry, String actionType, String oldValue, String newValue, String operator) {
    InquiryHandlingRecord record = new InquiryHandlingRecord();
    record.inquiry = inquiry;
    record.operatorId = operator;
    record.actionType = actionType;
    record.oldValue = oldValue;
    record.newValue = newValue;
    handlingRecords.saveAndFlush(record);
  }

  private ChatSessionResponse toResponse(ChatSession session) {
    String preview =
        messages
            .findTopBySessionIdOrderBySequenceDesc(session.id)
            .map(message -> preview(message.content, 120))
            .orElse(null);
    return ChatSessionResponse.from(session, preview);
  }

  private String preview(String content, int max) {
    if (content == null || content.isBlank()) {
      return null;
    }
    String trimmed = content.trim().replaceAll("\\s+", " ");
    return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
  }

  private String requireEmail(String rawEmail) {
    if (rawEmail == null || rawEmail.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "customer_email is required");
    }
    String email = rawEmail.trim();
    if (!EMAIL_PATTERN.matcher(email).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid customer_email");
    }
    return email;
  }

  private String normalizeTitle(String rawTitle) {
    return rawTitle == null || rawTitle.isBlank() ? DEFAULT_TITLE : rawTitle.trim();
  }

  private String normalizeStatus(String rawStatus) {
    if (rawStatus == null || rawStatus.isBlank()) {
      return null;
    }
    String status = rawStatus.trim();
    if (!ALLOWED_SESSION_STATUSES.contains(status)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid session status");
    }
    return status;
  }

  private String requireContent(String rawContent) {
    if (rawContent == null || rawContent.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "content is required");
    }
    return rawContent.trim();
  }

  private ResponseStatusException conflict(String reason) {
    return new ResponseStatusException(HttpStatus.CONFLICT, reason);
  }

  private OrderLink resolveOrderLink(String email, Long orderId) {
    if (orderId == null) {
      return null;
    }
    OrderEntity order =
        orders
            .findById(orderId)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Order not found"));
    Long customerId =
        customers.findByEmailIgnoreCase(email).map(customer -> customer.id).orElse(null);
    if (customerId == null || !customerId.equals(order.customerId)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Order does not belong to this customer");
    }
    return new OrderLink(order.id, order.orderNumber);
  }

  private record OrderLink(Long orderId, String orderNumber) {}
}
