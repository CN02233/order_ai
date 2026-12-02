package com.orderai.workbench.controller;

import com.orderai.workbench.api.ApiResponse;
import com.orderai.workbench.dto.request.InquiryCreateRequest;
import com.orderai.workbench.dto.request.InquiryHandlingUpdateRequest;
import com.orderai.workbench.dto.request.InquiryStatusUpdateRequest;
import com.orderai.workbench.dto.request.InquiryUpdateRequest;
import com.orderai.workbench.dto.response.AnalysisHistoryItem;
import com.orderai.workbench.dto.response.HandlingRecordItem;
import com.orderai.workbench.dto.response.InquiryHandlingResponse;
import com.orderai.workbench.dto.response.InquiryManagementResponse;
import com.orderai.workbench.dto.response.InquiryResponse;
import com.orderai.workbench.dto.response.InquiryStatusResponse;
import com.orderai.workbench.dto.response.ReanalyzeResponse;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.service.InquiryService;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/inquiries")
public class InquiryController {
  private final InquiryService service;
  private final InquiryRepository inquiries;

  public InquiryController(InquiryService service, InquiryRepository inquiries) {
    this.service = service;
    this.inquiries = inquiries;
  }

  /** Newest first, with every filter optional. */
  @GetMapping
  public ApiResponse<Page<InquiryManagementResponse>> list(
      @RequestParam(name = "customer_email", required = false) String customerEmail,
      @RequestParam(required = false) String subject,
      @RequestParam(required = false) String category,
      @RequestParam(name = "created_from", required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime createdFrom,
      @RequestParam(name = "created_to", required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          LocalDateTime createdTo,
      @PageableDefault(size = 10, sort = "createdAt", direction = Sort.Direction.DESC)
          Pageable pageable) {
    if (createdFrom != null && createdTo != null && createdFrom.isAfter(createdTo)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "created_from must be before created_to");
    }

    Specification<Inquiry> spec = (root, query, cb) -> cb.conjunction();
    if (customerEmail != null && !customerEmail.isBlank()) {
      spec =
          spec.and(
              (root, query, cb) ->
                  cb.like(
                      cb.lower(root.get("customerEmail")),
                      "%" + customerEmail.toLowerCase() + "%"));
    }
    if (subject != null && !subject.isBlank()) {
      spec =
          spec.and(
              (root, query, cb) ->
                  cb.like(cb.lower(root.get("subject")), "%" + subject.toLowerCase() + "%"));
    }
    if (category != null && !category.isBlank()) {
      spec = spec.and((root, query, cb) -> cb.equal(root.get("category"), category));
    }
    if (createdFrom != null) {
      spec =
          spec.and(
              (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("createdAt"), createdFrom));
    }
    if (createdTo != null) {
      spec = spec.and((root, query, cb) -> cb.lessThanOrEqualTo(root.get("createdAt"), createdTo));
    }

    Page<Inquiry> page = inquiries.findAll(spec, pageable);
    // EN: analysis_status is already on the inquiry row; no per-row (or bulk) history lookup.
    // 中文：analysis_status 已在咨询主记录上，无需逐行（或批量）查询分析历史。
    return ApiResponse.success(page.map(InquiryManagementResponse::from));
  }

  /**
   * EN: Full detail view of one inquiry, including the immutable AI analysis snapshot.
   * 中文：单条咨询的完整详情，包含不可人工修改的 AI 分析快照。
   */
  @GetMapping("/{id}")
  public ApiResponse<InquiryManagementResponse> detail(@PathVariable long id) {
    Inquiry inquiry =
        inquiries
            .findById(id)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Inquiry not found"));
    // EN: The inquiry row owns the newest-attempt status; the current analysis snapshot on the
    //     same row supplies the AI result fields. 中文：最新尝试状态由咨询主记录提供；同一行上的当前分析快照提供 AI 结果字段。
    return ApiResponse.success(InquiryManagementResponse.from(inquiry));
  }

  /**
   * EN: Partial update of business fields only. The request DTO deliberately has no AI analysis
   * fields, so ai_category and the analysis snapshot can never be changed here. 中文：只做业务字段的部分更新。请求
   * DTO 刻意不含 AI 分析字段，因此此处永远无法修改 ai_category 与分析快照。
   */
  @PutMapping("/{id}")
  public ApiResponse<InquiryManagementResponse> update(
      @PathVariable long id, @RequestBody InquiryUpdateRequest input) {
    // EN: The controller only binds and wraps. Category edits are forced through the service so the
    // old PUT path cannot bypass HUMAN source marking or handling history.
    // 中文：Controller 只负责绑定与包装。分类修改必须走 Service，旧 PUT 不能绕过 HUMAN 来源标记与处理历史。
    return ApiResponse.success(service.update(id, input));
  }

  /**
   * EN: Status transition. All rules and history writes live in the service; this method only binds
   * the request and wraps the result. 中文：状态流转。规则与历史写入都在 Service；此处只绑定请求并包装结果。
   */
  @PatchMapping("/{id}/status")
  public ApiResponse<InquiryStatusResponse> changeStatus(
      @PathVariable long id, @RequestBody(required = false) InquiryStatusUpdateRequest input) {
    // EN: required=false lets a literal JSON null reach this method as a null record. Reject it
    // here as 400 through the shared handler instead of letting input.status() throw a 500 NPE.
    // 中文：required=false 让 JSON 字面量 null 以 null 记录进入方法。在此显式拒绝并交给统一异常处理器返回
    // 400，避免 input.status() 抛出 NullPointerException 变成 500。
    if (input == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body must not be null");
    }
    return ApiResponse.success(service.changeStatus(id, input.status()));
  }

  /**
   * EN: Manual handling endpoint. All validation, source marking, optimistic locking and history
   * writes live in the service; this method only binds the request and wraps the result.
   *
   * <p>中文：人工处理接口。校验、来源标记、乐观锁与历史写入全部在 Service；此处只绑定请求并包装结果。
   */
  @PatchMapping("/{id}/handling")
  public ApiResponse<InquiryHandlingResponse> applyManualHandling(
      @PathVariable long id, @RequestBody(required = false) InquiryHandlingUpdateRequest input) {
    return ApiResponse.success(service.applyManualHandling(id, input));
  }

  /**
   * EN: Re-run AI analysis for an inquiry, appending a new history version. Business status and
   * human-owned fields are untouched. 中文：重新执行 AI 分析并追加新历史版本；业务状态与人工字段不受影响。
   */
  @PostMapping("/{id}/reanalyze")
  public ApiResponse<ReanalyzeResponse> reanalyze(@PathVariable long id) {
    return ApiResponse.success(service.reanalyze(id));
  }

  /**
   * EN: Full analysis history, oldest first, with is_current from current_analysis_id.
   * 中文：完整分析历史，按版本升序，is_current 由 current_analysis_id 推导。
   */
  @GetMapping("/{id}/analyses")
  public ApiResponse<List<AnalysisHistoryItem>> analyses(@PathVariable long id) {
    return ApiResponse.success(service.listAnalyses(id));
  }

  /**
   * EN: Read-only paged human operation history (20 per page by default, capped at 100 by the
   * shared spring.data.web.pageable config). The repository method name pins sorting to (createdAt,
   * id) ASC; a client-supplied sort is intentionally dropped so paging stays stable.
   *
   * <p>中文：只读分页人工操作历史（默认每页 20 条，由全局 spring.data.web.pageable 配置限制上限 100）。 Repository 方法名固定按
   * (createdAt, id) 升序；刻意丢弃客户端 sort 以保证分页稳定。
   */
  @GetMapping("/{id}/handling-records")
  public ApiResponse<Page<HandlingRecordItem>> handlingRecords(
      @PathVariable long id,
      @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.ASC)
          Pageable pageable) {
    PageRequest stablePage = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
    return ApiResponse.success(service.listHandlingRecords(id, stablePage));
  }

  @DeleteMapping("/{id}")
  public ApiResponse<Void> delete(@PathVariable long id) {
    // EN: The service owns the whole transaction and throws business 404/409 as
    //     ResponseStatusException. DB failures surface here, OUTSIDE the transaction boundary, so
    //     translation never continues work inside a rollback-only transaction.
    // 中文：Service 负责完整事务，业务 404/409 以 ResponseStatusException 抛出。数据库异常在此处（事务边界之外）暴露，
    //     转换过程绝不会在已标记回滚的事务中继续执行业务操作。
    try {
      service.delete(id);
    } catch (DataIntegrityViolationException integrity) {
      String code = deleteConflictCode(integrity);
      if (code == null) {
        // EN: Unrecognized constraint -> keep the 500 semantic; do not mask it as a delete
        //     conflict. 中文：无法识别的约束 -> 保持 500 语义，不伪装成删除冲突。
        throw integrity;
      }
      throw new ResponseStatusException(HttpStatus.CONFLICT, code);
    } catch (ObjectOptimisticLockingFailureException optimistic) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "INQUIRY_DELETE_CONFLICT");
    }
    return ApiResponse.success(null);
  }

  /**
   * EN: Recognize ONLY the two inquiry-history FK constraints by name; any other integrity error
   * returns null and is left to the generic 500 handler. Constraint names are stable identifiers
   * declared in schema.sql / V8; matching the name (case-insensitive) avoids guessing from a
   * vendor-specific message. 中文：只按名称识别咨询两张历史表的外键约束；其他完整性错误返回 null 并交给通用 500 处理。约束名是 schema.sql / V8
   * 中声明的稳定标识，按名称（忽略大小写）匹配，避免依赖厂商特定的错误文案猜测。
   */
  private static String deleteConflictCode(DataIntegrityViolationException exception) {
    Throwable root = exception.getMostSpecificCause();
    String message = root == null ? null : root.getMessage();
    if (message == null || message.isBlank()) {
      return null;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    if (lower.contains("fk_inquiry_analysis_inquiry")) {
      return "INQUIRY_DELETE_CONFLICT";
    }
    if (lower.contains("fk_inquiry_handling_inquiry")) {
      return "INQUIRY_DELETE_CONFLICT";
    }
    return null;
  }

  /**
   * Creates an inquiry from the dashboard form while honoring the idempotency key.
   *
   * <p>The raw request is handed over as a field map because the service classifies the text and
   * expects the same shape as the dashboard payload.
   */
  @PostMapping
  public ApiResponse<InquiryResponse> create(
      @RequestBody InquiryCreateRequest request, @RequestHeader("Idempotency-Key") String key) {
    Map<String, String> payload = new HashMap<>();
    payload.put("customer_email", request.customerEmail());
    payload.put("subject", request.subject());
    payload.put("body", request.body());
    // EN: The optional order id is forwarded as a string; the service validates existence and
    //     ownership and parses it. Omitted/null stays absent, so unlinked creation is unchanged.
    // 中文：可选订单 id 以字符串下发，由 Service 校验存在性与归属并解析。省略/null 时不放入，未关联创建保持不变。
    if (request.orderId() != null) {
      payload.put("order_id", Long.toString(request.orderId()));
    }
    return ApiResponse.success(service.create(payload, key));
  }
}
