package com.orderai.workbench.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.dto.response.ChatMessageResponse;
import com.orderai.workbench.dto.response.InquiryAnalysisResponse;
import com.orderai.workbench.entity.ChatMessage;
import com.orderai.workbench.entity.ChatSession;
import com.orderai.workbench.entity.Customer;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.entity.Product;
import com.orderai.workbench.repository.ChatMessageRepository;
import com.orderai.workbench.repository.ChatSessionRepository;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.OrderRepository;
import com.orderai.workbench.repository.ProductRepository;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * EN: Proxy the Python SSE stream to the browser and persist the final result. No database
 * transaction is held while the remote LLM is streaming.
 *
 * <p>中文：把 Python SSE 流代理给浏览器，并在结束时持久化最终结果。远程 LLM 流式期间不持有数据库事务。
 */
@Service
public class ChatStreamService {
  private static final Logger log = LoggerFactory.getLogger(ChatStreamService.class);

  private static final int HISTORY_LIMIT = 12;
  private static final Set<String> ALLOWED_CATEGORIES =
      Set.of("ORDER_QUERY", "PRODUCT_INQUIRY", "REFUND", "COMPLAINT", "OTHER");
  private static final Set<String> ALLOWED_PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");

  private final ChatSessionService chatSessions;
  private final ChatSessionRepository sessions;
  private final ChatMessageRepository messages;
  private final CustomerRepository customers;
  private final OrderRepository orders;
  private final ProductRepository products;
  private final AnalysisRunService analysisRuns;
  private final ObjectMapper mapper;
  private final HttpClient httpClient;

  @Value("${app.ai.base-url:http://127.0.0.1:8000}")
  private String pythonBaseUrl;

  public ChatStreamService(
      ChatSessionService chatSessions,
      ChatSessionRepository sessions,
      ChatMessageRepository messages,
      CustomerRepository customers,
      OrderRepository orders,
      ProductRepository products,
      AnalysisRunService analysisRuns,
      ObjectMapper mapper) {
    this.chatSessions = chatSessions;
    this.sessions = sessions;
    this.messages = messages;
    this.customers = customers;
    this.orders = orders;
    this.products = products;
    this.analysisRuns = analysisRuns;
    this.mapper = mapper;
    // EN: Force HTTP/1.1: the default JDK client sends an h2c upgrade that uvicorn rejects,
    //     which surfaces as a 422 and an IOException before any LLM call can start.
    // 中文：固定 HTTP/1.1：JDK 默认客户端会发送 h2c 升级请求，uvicorn 会拒绝并产生 422/IOException，
    //     导致 LLM 调用根本不会发生。
    this.httpClient =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
  }

  /**
   * EN: Persist a new customer message, then stream its AI reply. 中文：落库新的客户消息，再流式生成 AI 回复。
   */
  public SseEmitter stream(long sessionId, String content) {
    chatSessions.appendCustomerMessage(sessionId, content);
    return streamExistingMessage(sessionId);
  }

  /**
   * EN: Regenerate the AI reply for the latest persisted customer message. A retry must not create
   *     a second customer turn. 中文：针对最近一条已落库的客户消息重新生成回复；重试不得产生第二条客户消息。
   */
  public SseEmitter retry(long sessionId) {
    ChatSession session =
        sessions
            .findById(sessionId)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat session not found"));
    if ("CLOSED".equals(session.status)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Session is closed");
    }
    messages
        .findTopBySessionIdAndSenderTypeOrderBySequenceDesc(sessionId, "CUSTOMER")
        .orElseThrow(
            () ->
                new ResponseStatusException(HttpStatus.CONFLICT, "No customer message to retry"));
    return streamExistingMessage(sessionId);
  }

  /** EN: Stream the AI reply using already persisted history. 中文：基于已落库历史流式生成 AI 回复。 */
  private SseEmitter streamExistingMessage(long sessionId) {
    SseEmitter emitter = new SseEmitter(120_000L);
    AtomicBoolean clientGone = new AtomicBoolean(false);
    emitter.onError(
        error -> log.warn("Chat SSE client error: {}", error.getClass().getSimpleName()));
    emitter.onTimeout(emitter::complete);

    ChatSession session = sessions.findById(sessionId).orElseThrow();
    if ("WAITING_HUMAN".equals(session.status)) {
      send(emitter, "status", Map.of("status", "waiting_human"), clientGone);
      emitter.complete();
      return emitter;
    }

    StringBuilder reply = new StringBuilder();
    JsonNode doneNode = null;
    String pythonErrorCode = null;
    String pythonErrorMessage = null;
    boolean[] errorSent = {false};
    AnalysisRunService.AnalysisAttempt attempt = null;

    try {
      if (session.inquiryId != null) {
        attempt = analysisRuns.begin(session.inquiryId);
      }

      HttpRequest request =
          HttpRequest.newBuilder(URI.create(normalizedBaseUrl() + "/chat/stream"))
              .timeout(Duration.ofSeconds(90))
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      mapper.writeValueAsString(buildContext(session))))
              .build();
      HttpResponse<InputStream> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
      if (response.statusCode() < 200 || response.statusCode() >= 300) {
        throw new IOException("python status " + response.statusCode());
      }

      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
        String line;
        String event = null;
        StringBuilder data = new StringBuilder();
        while ((line = reader.readLine()) != null) {
          if (line.isEmpty()) {
            if (event != null) {
              EventResult result =
                  dispatch(
                      event,
                      data.toString(),
                      emitter,
                      reply,
                      doneNode,
                      pythonErrorCode,
                      pythonErrorMessage,
                      clientGone,
                      errorSent);
              doneNode = result.doneNode();
              pythonErrorCode = result.errorCode();
              pythonErrorMessage = result.errorMessage();
              event = null;
              data.setLength(0);
            }
            continue;
          }
          if (line.startsWith("event:")) {
            event = line.substring(6).trim();
          } else if (line.startsWith("data:")) {
            if (data.length() > 0) {
              data.append('\n');
            }
            data.append(line.substring(5).trim());
          }
        }
        if (event != null) {
          EventResult result =
              dispatch(
                  event,
                  data.toString(),
                  emitter,
                  reply,
                  doneNode,
                  pythonErrorCode,
                  pythonErrorMessage,
                  clientGone,
                  errorSent);
          doneNode = result.doneNode();
          pythonErrorCode = result.errorCode();
          pythonErrorMessage = result.errorMessage();
        }
      }

      if (pythonErrorCode == null && doneNode != null) {
        persistSuccess(session, attempt, reply, doneNode, emitter, clientGone);
      } else {
        String code = safeCode(pythonErrorCode);
        persistFailure(session, attempt, code, emitter, clientGone, errorSent);
      }
    } catch (Exception error) {
      log.warn(
          "Chat stream failed sessionId={} errorType={}",
          sessionId,
          error.getClass().getSimpleName());
      persistFailure(session, attempt, "AI_UNAVAILABLE", emitter, clientGone, errorSent);
    } finally {
      emitter.complete();
    }
    return emitter;
  }

  private EventResult dispatch(
      String event,
      String rawData,
      SseEmitter emitter,
      StringBuilder reply,
      JsonNode previousDone,
      String previousErrorCode,
      String previousErrorMessage,
      AtomicBoolean clientGone,
      boolean[] errorSent) {
    JsonNode data;
    try {
      data = mapper.readTree(rawData);
    } catch (Exception error) {
      return new EventResult(previousDone, previousErrorCode, previousErrorMessage);
    }
    switch (event) {
      case "delta" -> {
        String chunk = data.path("content").asText("");
        reply.append(chunk);
        send(emitter, "delta", Map.of("content", chunk), clientGone);
      }
      case "intent" -> send(emitter, "intent", data, clientGone);
      case "error" -> {
        String code = data.path("code").asText("AI_UNAVAILABLE");
        String message =
            data.path("message").asText("AI service is unavailable. Please try again.");
        if (!errorSent[0]) {
          send(emitter, "error", Map.of("code", code, "message", message), clientGone);
          errorSent[0] = true;
        }
        return new EventResult(previousDone, code, message);
      }
      case "done" -> {
        return new EventResult(data, previousErrorCode, previousErrorMessage);
      }
      default -> send(emitter, event, data, clientGone);
    }
    return new EventResult(previousDone, previousErrorCode, previousErrorMessage);
  }

  private void persistSuccess(
      ChatSession session,
      AnalysisRunService.AnalysisAttempt attempt,
      StringBuilder reply,
      JsonNode doneNode,
      SseEmitter emitter,
      AtomicBoolean clientGone) {
    String content = doneNode.path("content").asText(reply.toString()).trim();
    JsonNode analysisNode = doneNode.path("analysis");
    InquiryAnalysisResponse analysis = null;
    Long analysisId = null;
    try {
      analysis = validateAnalysis(analysisNode);
      if (attempt != null) {
        var completed = analysisRuns.completeSuccess(session.inquiryId, attempt, analysis);
        analysisId = completed == null ? null : completed.id;
      }
    } catch (Exception error) {
      log.warn("Chat analysis invalid errorType={}", error.getClass().getSimpleName());
      if (attempt != null) {
        analysisRuns.completeFailure(session.inquiryId, attempt, "AI_INVALID_RESPONSE");
      }
      chatSessions.appendAiFailure(session.id, "AI_INVALID_RESPONSE");
      chatSessions.markAnalysisFailed(session.id);
      send(
          emitter,
          "error",
          Map.of(
              "code",
              "AI_INVALID_RESPONSE",
              "message",
              "AI service returned an invalid reply. Please try again."),
          clientGone);
      return;
    }

    ChatMessageResponse saved = chatSessions.appendAiSuccess(session.id, content, analysisId);
    chatSessions.applySuccessfulAnalysis(session.id, analysis);
    send(
        emitter,
        "done",
        Map.of(
            "message_id", saved.id(),
            "analysis_status", "SUCCESS",
            "analysis_source", analysis.analysisSource()),
        clientGone);
  }

  private void persistFailure(
      ChatSession session,
      AnalysisRunService.AnalysisAttempt attempt,
      String safeCode,
      SseEmitter emitter,
      AtomicBoolean clientGone,
      boolean[] errorSent) {
    if (attempt != null) {
      analysisRuns.completeFailure(session.inquiryId, attempt, safeCode);
    }
    chatSessions.appendAiFailure(session.id, safeCode);
    chatSessions.markAnalysisFailed(session.id);
    if (!errorSent[0]) {
      send(
          emitter,
          "error",
          Map.of("code", safeCode, "message", "AI service is unavailable. Please try again."),
          clientGone);
      errorSent[0] = true;
    }
  }

  private Map<String, Object> buildContext(ChatSession session) {
    Map<String, Object> context = new HashMap<>();
    context.put("session_id", session.id);
    context.put("customer_email", session.customerEmail);
    context.put("title", session.title);

    List<ChatMessage> usableHistory =
        messages.findBySessionIdOrderBySequenceAsc(session.id).stream()
            .filter(message -> message.content != null && !message.content.isBlank())
            .toList();
    int from = Math.max(0, usableHistory.size() - HISTORY_LIMIT);
    List<Map<String, String>> turns = new ArrayList<>();
    for (ChatMessage message : usableHistory.subList(from, usableHistory.size())) {
      turns.add(Map.of("role", message.senderType, "content", message.content));
    }
    context.put("messages", turns);

    context.put("linked_order", session.orderId == null ? null : orderSnapshot(session.orderId));
    // EN: Must match ChatStreamRequest.orders on the Python side; a different key is silently
    //     ignored by Pydantic and the LLM would see "no customer orders".
    // 中文：必须与 Python 的 ChatStreamRequest.orders 同名；字段名不符会被 Pydantic 静默忽略，
    //     导致 LLM 误以为客户没有订单。
    context.put("orders", customerOrders(session.customerEmail));
    context.put("products", productSnapshots());
    return context;
  }

  private List<Map<String, Object>> customerOrders(String email) {
    return customers
        .findByEmailIgnoreCase(email)
        .map(
            customer ->
                orders.findByCustomerId(customer.id).stream()
                    .limit(10)
                    .map(this::orderMap)
                    .toList())
        .orElse(List.of());
  }

  private Map<String, Object> orderSnapshot(Long orderId) {
    return orders.findById(orderId).map(this::orderMap).orElse(null);
  }

  private Map<String, Object> orderMap(OrderEntity order) {
    Map<String, Object> map = new HashMap<>();
    map.put("order_id", order.id);
    map.put("order_number", order.orderNumber);
    map.put("status", order.status);
    map.put("tracking_number", order.trackingNumber);
    map.put("total_amount", order.totalAmount == null ? null : order.totalAmount.toPlainString());
    map.put("created_at", order.createdAt == null ? null : order.createdAt.toString());
    return map;
  }

  private List<Map<String, Object>> productSnapshots() {
    return products.findAll(PageRequest.of(0, 20)).stream().map(this::productMap).toList();
  }

  private Map<String, Object> productMap(Product product) {
    Map<String, Object> map = new HashMap<>();
    map.put("sku", product.sku);
    map.put("name", product.name);
    map.put("stock", product.stock);
    map.put("price", product.price == null ? null : product.price.toPlainString());
    return map;
  }

  private InquiryAnalysisResponse validateAnalysis(JsonNode node) {
    InquiryAnalysisResponse analysis;
    try {
      analysis = mapper.treeToValue(node, InquiryAnalysisResponse.class);
    } catch (JsonProcessingException error) {
      throw new IllegalArgumentException("invalid analysis json");
    }
    if (analysis == null
        || !ALLOWED_CATEGORIES.contains(analysis.category())
        || analysis.confidence() == null
        || analysis.confidence() < 0
        || analysis.confidence() > 1
        || analysis.needsHumanReview() == null) {
      throw new IllegalArgumentException("invalid analysis");
    }
    if ("AI".equals(analysis.analysisSource())) {
      if (analysis.priority() == null || !ALLOWED_PRIORITIES.contains(analysis.priority())) {
        throw new IllegalArgumentException("invalid priority");
      }
    } else if ("RULE_BASED".equals(analysis.analysisSource())) {
      if (analysis.priority() != null) {
        throw new IllegalArgumentException("rule-based priority must be null");
      }
    } else {
      throw new IllegalArgumentException("invalid analysis source");
    }
    return analysis;
  }

  private String normalizedBaseUrl() {
    String base = pythonBaseUrl == null ? "http://127.0.0.1:8000" : pythonBaseUrl.trim();
    return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
  }

  private String safeCode(String pythonCode) {
    if ("LLM request timed out".equals(pythonCode)) {
      return "AI_TIMEOUT";
    }
    if (pythonCode != null && pythonCode.startsWith("LLM returned")) {
      return "AI_INVALID_RESPONSE";
    }
    return "AI_UNAVAILABLE";
  }

  private void send(SseEmitter emitter, String event, Object data, AtomicBoolean clientGone) {
    if (clientGone.get()) {
      return;
    }
    try {
      emitter.send(SseEmitter.event().name(event).data(data));
    } catch (IOException | IllegalStateException error) {
      clientGone.set(true);
      log.warn("Chat SSE send failed errorType={}", error.getClass().getSimpleName());
    }
  }

  private record EventResult(JsonNode doneNode, String errorCode, String errorMessage) {}
}
