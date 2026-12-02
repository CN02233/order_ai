package com.orderai.workbench.controller;

import com.orderai.workbench.api.ApiResponse;
import com.orderai.workbench.dto.request.ChatHandoffRequest;
import com.orderai.workbench.dto.request.ChatMessageCreateRequest;
import com.orderai.workbench.dto.request.ChatOrderUpdateRequest;
import com.orderai.workbench.dto.request.ChatSessionCreateRequest;
import com.orderai.workbench.dto.response.ChatHandoffResponse;
import com.orderai.workbench.dto.response.ChatMessageResponse;
import com.orderai.workbench.dto.response.ChatSessionResponse;
import com.orderai.workbench.service.ChatSessionService;
import com.orderai.workbench.service.ChatStreamService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** EN: T9 customer chat session and message API. 中文：T9 客户会话与消息 API。 */
@RestController
@RequestMapping("/api/chat/sessions")
public class ChatController {
  private final ChatSessionService service;
  private final ChatStreamService streamService;

  public ChatController(ChatSessionService service, ChatStreamService streamService) {
    this.service = service;
    this.streamService = streamService;
  }

  @PostMapping
  public ApiResponse<ChatSessionResponse> create(@RequestBody ChatSessionCreateRequest request) {
    return ApiResponse.success(
        service.create(request.customerEmail(), request.title(), request.orderId()));
  }

  @GetMapping
  public ApiResponse<Page<ChatSessionResponse>> list(
      @RequestParam(name = "customer_email") String customerEmail,
      @PageableDefault(size = 20, sort = "lastMessageAt", direction = Sort.Direction.DESC)
          Pageable pageable) {
    return ApiResponse.success(service.list(customerEmail, pageable));
  }

  /**
   * EN: Agent-facing session queue across all customers, with an optional status filter.
   * 中文：客服侧跨客户会话队列，支持可选状态筛选。
   */
  @GetMapping("/agent")
  public ApiResponse<Page<ChatSessionResponse>> listForAgent(
      @RequestParam(required = false) String status,
      @PageableDefault(size = 20) Pageable pageable) {
    return ApiResponse.success(service.listForAgent(status, pageable));
  }

  @GetMapping("/{id}")
  public ApiResponse<ChatSessionResponse> get(@PathVariable long id) {
    return ApiResponse.success(service.get(id));
  }

  @GetMapping("/{id}/messages")
  public ApiResponse<Page<ChatMessageResponse>> messages(
      @PathVariable long id,
      @PageableDefault(size = 50, sort = "sequence", direction = Sort.Direction.ASC)
          Pageable pageable) {
    return ApiResponse.success(service.listMessages(id, pageable));
  }

  @PatchMapping("/{id}/order")
  public ApiResponse<ChatSessionResponse> updateOrder(
      @PathVariable long id, @RequestBody ChatOrderUpdateRequest request) {
    return ApiResponse.success(service.updateOrder(id, request.orderId()));
  }

  @PostMapping("/{id}/messages")
  public ApiResponse<ChatMessageResponse> appendCustomerMessage(
      @PathVariable long id, @RequestBody ChatMessageCreateRequest request) {
    return ApiResponse.success(service.appendCustomerMessage(id, request.content()));
  }

  @PostMapping(value = "/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter streamMessage(
      @PathVariable long id, @RequestBody ChatMessageCreateRequest request) {
    return streamService.stream(id, request.content());
  }

  /**
   * EN: Regenerate the reply for the latest customer message without duplicating that turn.
   * 中文：针对最近一条客户消息重新生成回复，不重复写入客户消息。
   */
  @PostMapping("/{id}/messages/retry")
  public SseEmitter retryMessage(@PathVariable long id) {
    return streamService.retry(id);
  }

  @PostMapping("/{id}/handoff")
  public ApiResponse<ChatHandoffResponse> handoff(
      @PathVariable long id, @RequestBody(required = false) ChatHandoffRequest request) {
    String reason = request == null ? null : request.reason();
    ChatMessageResponse message = service.handoff(id, reason);
    return ApiResponse.success(
        new ChatHandoffResponse(
            message.sessionId(), service.get(message.sessionId()).status(), message.id()));
  }

  /**
   * EN: Resolve goes through the service so status guards and history rules stay in one place.
   * 中文：解决操作统一经过 Service，状态守卫与历史规则只在一处维护。
   */
  @PostMapping("/{id}/resolve")
  public ApiResponse<ChatSessionResponse> resolve(@PathVariable long id) {
    return ApiResponse.success(service.resolve(id));
  }

  @PostMapping("/{id}/human-messages")
  public ApiResponse<ChatMessageResponse> humanMessage(
      @PathVariable long id, @RequestBody ChatMessageCreateRequest request) {
    return ApiResponse.success(service.appendHumanMessage(id, request.content(), null));
  }

  @PostMapping("/{id}/resume-ai")
  public ApiResponse<ChatHandoffResponse> resumeAi(@PathVariable long id) {
    ChatMessageResponse message = service.resumeAi(id);
    return ApiResponse.success(
        new ChatHandoffResponse(
            message.sessionId(), service.get(message.sessionId()).status(), message.id()));
  }
}
