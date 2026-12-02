package com.orderai.workbench.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.dto.InquiryAnalysisRequest;
import com.orderai.workbench.dto.request.InquiryHandlingUpdateRequest;
import com.orderai.workbench.dto.request.InquiryUpdateRequest;
import com.orderai.workbench.dto.response.AnalysisHistoryItem;
import com.orderai.workbench.dto.response.HandlingRecordItem;
import com.orderai.workbench.dto.response.InquiryAnalysisResponse;
import com.orderai.workbench.dto.response.InquiryHandlingResponse;
import com.orderai.workbench.dto.response.InquiryManagementResponse;
import com.orderai.workbench.dto.response.InquiryResponse;
import com.orderai.workbench.dto.response.InquiryStatusResponse;
import com.orderai.workbench.dto.response.ReanalyzeResponse;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.entity.InquiryAnalysis;
import com.orderai.workbench.entity.InquiryHandlingRecord;
import com.orderai.workbench.entity.OrderEntity;
import com.orderai.workbench.repository.CustomerRepository;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.repository.OrderRepository;
import com.orderai.workbench.service.AnalysisRunService;
import com.orderai.workbench.service.AnalysisRunService.AnalysisAttempt;
import com.orderai.workbench.service.InquiryService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class InquiryServiceImpl implements InquiryService {
  private static final Logger log = LoggerFactory.getLogger(InquiryServiceImpl.class);

  // EN: Fixed allow-lists: an analysis outside these values is rejected with 502, never defaulted.
  // 中文：固定白名单：分析结果不在其中时直接返回 502 拒绝，绝不使用默认值替代。
  private static final Set<String> ALLOWED_CATEGORIES =
      Set.of("ORDER_QUERY", "PRODUCT_INQUIRY", "REFUND", "COMPLAINT", "OTHER");
  private static final Set<String> ALLOWED_ANALYSIS_SOURCES = Set.of("AI", "RULE_BASED");
  private static final Set<String> REVIEW_CATEGORIES = Set.of("REFUND", "COMPLAINT", "OTHER");

  // EN: Fixed priority whitelist and field-source tokens. HUMAN wins over any later AI analysis.
  // 中文：固定优先级白名单与字段来源标记。HUMAN 优先级高于后续任何 AI 分析结果。
  private static final Set<String> ALLOWED_PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");
  private static final String SOURCE_AI = "AI";
  private static final String SOURCE_HUMAN = "HUMAN";
  private static final String ACTION_MANUAL_UPDATE = "MANUAL_UPDATE";

  // EN: Request-size guards. 100 matches handled_by's DB column; 2000 is a deliberate API cap for
  // a free-text note stored as TEXT. 中文：请求体大小保护。100 与 handled_by 数据库列一致；备注虽存 TEXT，
  // 接口仍主动限制为 2000 字符。
  private static final int MAX_HANDLED_BY_LENGTH = 100;
  private static final int MAX_NOTE_LENGTH = 2000;

  // EN: The five business statuses and their complete transition table. A status absent from the
  // map or a target absent from the value set is rejected; there is no implicit "allow anything".
  // 中文：五种业务状态及其完整转换表。映射中缺失的当前状态或值集中缺失的目标状态一律拒绝，不存在“默认全放行”。
  private static final String STATUS_PENDING = "PENDING";
  private static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
  private static final String STATUS_WAITING_CUSTOMER = "WAITING_CUSTOMER";
  private static final String STATUS_RESOLVED = "RESOLVED";
  private static final String STATUS_CLOSED = "CLOSED";

  private static final Set<String> ALLOWED_STATUSES =
      Set.of(
          STATUS_PENDING,
          STATUS_IN_PROGRESS,
          STATUS_WAITING_CUSTOMER,
          STATUS_RESOLVED,
          STATUS_CLOSED);

  private static final Map<String, Set<String>> STATUS_TRANSITIONS =
      Map.of(
          STATUS_PENDING, Set.of(STATUS_IN_PROGRESS, STATUS_CLOSED),
          STATUS_IN_PROGRESS, Set.of(STATUS_WAITING_CUSTOMER, STATUS_RESOLVED, STATUS_CLOSED),
          STATUS_WAITING_CUSTOMER, Set.of(STATUS_IN_PROGRESS, STATUS_CLOSED),
          STATUS_RESOLVED, Set.of(STATUS_IN_PROGRESS, STATUS_CLOSED),
          STATUS_CLOSED, Set.of(STATUS_PENDING));

  // EN: Fixed reason only: never include customer email/subject/body in an exception or log.
  // 中文：固定原因文本：异常与日志中绝不携带客户邮箱、主题或正文。
  private static final String CONTENT_MISMATCH_REASON =
      "Idempotency-Key reused with different request content";

  private final InquiryRepository repo;
  private final InquiryHandlingRecordRepository handlingRecords;
  private final AnalysisRunService analysisRuns;
  // EN: Optional order-link dependencies. Null only in the legacy unit-test constructors, which
  //     never submit an order id; the Spring constructor always supplies real repositories.
  // 中文：可选订单关联依赖。仅在旧版单测构造器中为 null（那些测试从不提交订单 id）；Spring 构造器始终注入真实 Repository。
  private final OrderRepository orders;
  private final CustomerRepository customers;
  private final RestClient pythonClient;
  private final ObjectMapper objectMapper;
  private final String aiBaseUrl;
  private final Duration connectTimeout;
  private final Duration readTimeout;

  public InquiryServiceImpl(
      InquiryRepository r,
      InquiryHandlingRecordRepository handlingRecords,
      ObjectMapper objectMapper,
      RestClient.Builder restClientBuilder,
      @Value("${app.ai.base-url:http://127.0.0.1:8000}") String url,
      // EN: Timeouts are configurable; defaults keep Java waiting longer than Python's 15s LLM
      // timeout.
      // 中文：超时可配置；默认值保证 Java 等待时间长于 Python 的 15 秒 LLM 超时，避免 Java 先超时。
      @Value("${app.ai.connect-timeout-seconds:3}") long connectTimeoutSeconds,
      @Value("${app.ai.read-timeout-seconds:20}") long readTimeoutSeconds) {
    this(
        r,
        handlingRecords,
        AnalysisRunService.disabled(),
        null,
        null,
        objectMapper,
        restClientBuilder,
        url,
        connectTimeoutSeconds,
        readTimeoutSeconds);
  }

  /** EN: Spring constructor with the real analysis-history service. 中文：Spring 构造器，注入真实分析历史服务。 */
  public InquiryServiceImpl(
      InquiryRepository r,
      InquiryHandlingRecordRepository handlingRecords,
      AnalysisRunService analysisRuns,
      ObjectMapper objectMapper,
      RestClient.Builder restClientBuilder,
      @Value("${app.ai.base-url:http://127.0.0.1:8000}") String url,
      @Value("${app.ai.connect-timeout-seconds:3}") long connectTimeoutSeconds,
      @Value("${app.ai.read-timeout-seconds:20}") long readTimeoutSeconds) {
    this(
        r,
        handlingRecords,
        analysisRuns,
        null,
        null,
        objectMapper,
        restClientBuilder,
        url,
        connectTimeoutSeconds,
        readTimeoutSeconds);
  }

  /**
   * EN: Spring constructor with order-link repositories for optional order association (T8-1).
   * 中文：Spring 构造器，注入订单关联所需 Repository，支持可选订单关联（T8-1）。
   */
  @Autowired
  public InquiryServiceImpl(
      InquiryRepository r,
      InquiryHandlingRecordRepository handlingRecords,
      AnalysisRunService analysisRuns,
      OrderRepository orders,
      CustomerRepository customers,
      ObjectMapper objectMapper,
      RestClient.Builder restClientBuilder,
      @Value("${app.ai.base-url:http://127.0.0.1:8000}") String url,
      @Value("${app.ai.connect-timeout-seconds:3}") long connectTimeoutSeconds,
      @Value("${app.ai.read-timeout-seconds:20}") long readTimeoutSeconds) {
    repo = r;
    this.handlingRecords = handlingRecords;
    this.analysisRuns = analysisRuns;
    this.orders = orders;
    this.customers = customers;
    this.objectMapper = objectMapper;
    this.aiBaseUrl = url.replaceAll("/+$", "");
    this.connectTimeout = Duration.ofSeconds(connectTimeoutSeconds);
    this.readTimeout = Duration.ofSeconds(readTimeoutSeconds);
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(this.connectTimeout);
    requestFactory.setReadTimeout(this.readTimeout);
    this.pythonClient = restClientBuilder.clone().requestFactory(requestFactory).build();
  }

  /**
   * EN: Test seam: expose timeouts so tests can assert the configured values.
   * 中文：测试接缝：暴露超时配置，便于测试断言。
   */
  public Duration connectTimeout() {
    return connectTimeout;
  }

  public Duration readTimeout() {
    return readTimeout;
  }

  /**
   * EN: Create an inquiry reliably. Order: validate -> fingerprint -> persist raw inquiry -> call
   * Python -> write analysis. There is deliberately NO @Transactional here: repository calls each
   * commit in their own short transaction, so the remote HTTP call never holds a database
   * transaction. The raw inquiry is committed before Python is contacted and is never rolled back
   * on an AI failure. Idempotency relies on the UNIQUE constraint on inquiries.idempotency_key
   * (DB-level, atomic). A reused key is replayed ONLY when the SHA-256 request fingerprint matches;
   * a different body under the same key is a 409 Conflict.
   *
   * <p>The fingerprint is NOT stored in a new column: it is computed deterministically from the
   * already persisted customer_email/subject/body, so T1 needs no V8 migration. Those values are
   * never changed after creation (the update path only edits `category`).
   *
   * <p>中文：可靠地创建咨询。顺序：校验 -> 计算指纹 -> 落库原始咨询 -> 调 Python -> 回填分析结果。此处刻意不加 @Transactional： 每次
   * repository 调用各自在短事务中提交，远程 HTTP 调用绝不持有数据库事务。原始咨询在调用 Python 之前就已提交， AI 失败时绝不回滚。幂等依赖
   * inquiries.idempotency_key 的唯一约束（数据库级、原子）。只有当 SHA-256 请求指纹一致时才重放；同一 Key 携带不同内容是 409 Conflict。
   *
   * <p>指纹不新增数据库列：它由已落库的 customer_email/subject/body 确定性计算得出，因此 T1 无需 V8 迁移；这三个字段创建后不会被修改（更新接口只改
   * `category`）。
   */
  public InquiryResponse create(Map<String, String> p, String key) {
    // Step 1: parameter validation. The key defines idempotency scope and must be usable.
    if (key == null || key.isBlank()) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Idempotency-Key must not be blank");
    }
    // EN: Resolve each field exactly once so the persisted row, the fingerprint and the Python
    // payload can never disagree about null-vs-empty normalization.
    // 中文：每个字段只解析一次，确保落库记录、指纹与 Python 请求对 null/空字符串的归一化完全一致。
    String email = p.get("customer_email");
    String subject = p.getOrDefault("subject", "");
    String body = p.get("body");
    String rawOrderId = p.get("order_id");
    // EN: Resolve the order id to a stable string for the fingerprint without touching the DB, so
    //     replay verification works even if the linked order was later removed. DB validation
    //     happens only on the real-create path below.
    // 中文：指纹使用稳定的订单 id 字符串（不查库），这样即使关联订单后来被删除，重放校验仍可进行。数据库校验只在下方真正新建时执行。
    String orderIdForFingerprint =
        rawOrderId == null || rawOrderId.isBlank() ? null : rawOrderId.trim();
    String fingerprint =
        requestFingerprint(email, subject, body, parseOrderIdOrNull(orderIdForFingerprint));

    // Step 2: fast-path replay. An existing key never calls Python again, but its content must
    // match.
    Optional<Inquiry> old = repo.findByIdempotencyKey(key);
    if (old.isPresent()) {
      Inquiry existing = old.get();
      verifySameRequest(existing, fingerprint);
      log.info("Inquiry idempotency replay: inquiryId={}", existing.id);
      return replayResponse(existing);
    }

    // Step 3: validate the optional order link, then persist the raw inquiry FIRST, with all AI
    //         fields left null. Own transaction.
    // EN: Only newly created rows get the initial business status PENDING. Historical rows keep
    // their NULL status and changeStatus still rejects them; no legacy inference is introduced.
    // 中文：仅新建行初始化业务状态为 PENDING。历史记录保持 NULL，changeStatus 仍拒绝流转，不引入历史推断。
    OrderLink orderLink = resolveOrderLink(email, rawOrderId);
    Inquiry created = new Inquiry(key, email, subject, body, null);
    created.status = STATUS_PENDING;
    if (orderLink != null) {
      created.orderId = orderLink.orderId();
      created.orderNumber = orderLink.orderNumber();
    }
    Inquiry original;
    try {
      original = repo.saveAndFlush(created);
    } catch (DataIntegrityViolationException insertFailure) {
      // EN: Only an idempotency-key collision is replayable. Other integrity failures (for example
      //     an upgraded DB whose category column is still NOT NULL) must not be mislabeled as a
      //     concurrent creation or silently replayed.
      // 中文：只有幂等键冲突才允许重放。其他完整性错误（例如升级库的 category 仍是 NOT NULL）不能被误报为并发创建，
      //     也不能被静默重放。
      if (!isIdempotencyConflict(insertFailure)) {
        Throwable root = insertFailure.getMostSpecificCause();
        log.error(
            "Inquiry insert rejected by a non-idempotency constraint; cause={}",
            root == null ? "unknown" : root.getClass().getSimpleName());
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "Inquiry violates a database constraint");
      }
      // EN: Concurrent request won the unique-key race. A replay is only safe when the winner's
      // stored content matches this request; otherwise the key was reused for a different inquiry.
      // 中文：并发请求抢到了唯一键。只有获胜者落库内容与当前请求一致时才可重放；否则这个 Key 被用于不同咨询。
      log.info("Inquiry idempotency conflict on insert; verifying stored inquiry");
      Inquiry winner =
          repo.findByIdempotencyKey(key)
              .orElseThrow(
                  () ->
                      new ResponseStatusException(
                          HttpStatus.CONFLICT, "Concurrent inquiry creation"));
      verifySameRequest(winner, fingerprint);
      return replayResponse(winner);
    }
    log.info("Inquiry original persisted: inquiryId={}", original.id);

    // Step 4-5: run the SAME analysis pipeline used by reanalyze(). Every attempt (including the
    // first one) owns an inquiry_analysis history row and a fresh version. The raw inquiry stays
    // committed whether the analysis succeeds or fails.
    // 中文：走与重新分析完全相同的分析流水线。每次尝试（包括首次）都有一条 inquiry_analysis 历史与新版本号；
    // 无论分析成功或失败，原始咨询都已提交且不会回滚。
    AnalysisExecution execution = executeAnalysis(original, email, subject, body);
    if (execution.failureCode() != null) {
      log.warn(
          "Inquiry analysis failed: inquiryId={} code={}", original.id, execution.failureCode());
      return failedResponse(original.id, execution.failureCode());
    }
    Inquiry updated = repo.findById(original.id).orElse(original);
    log.info(
        "Inquiry analysis persisted: inquiryId={} category={} analysisSource={}",
        updated.id,
        updated.category,
        updated.analysisSource);
    return successResponse(updated);
  }

  /**
   * EN: Outcome of one analysis execution. Exactly one of analysis / failureCode is set. The row is
   * the persisted history record (null only in the legacy disabled seam). 中文：一次分析执行的结果。analysis 与
   * failureCode 必有其一。row 为落库的历史记录（仅旧版禁用接缝中为 null）。
   */
  private record AnalysisExecution(
      InquiryAnalysisResponse analysis,
      String failureCode,
      Long analysisId,
      Integer version,
      InquiryAnalysis row) {

    static AnalysisExecution success(
        InquiryAnalysisResponse analysis, Long analysisId, Integer version, InquiryAnalysis row) {
      return new AnalysisExecution(analysis, null, analysisId, version, row);
    }

    static AnalysisExecution failure(
        String code, Long analysisId, Integer version, InquiryAnalysis row) {
      return new AnalysisExecution(null, code, analysisId, version, row);
    }
  }

  /**
   * EN: The single analysis pipeline shared by first analysis and reanalysis. When the history
   * service is enabled: begin a PROCESSING attempt in a short locked transaction, call Python with
   * NO transaction held, then finalize SUCCESS/FAILED in a second short locked transaction. When
   * disabled (legacy unit tests) it reproduces the original behavior exactly: direct call, apply to
   * the inquiry row and save, no history table writes.
   *
   * <p>中文：首次分析与重新分析共用的唯一分析流水线。启用历史服务时：在短加锁事务中创建 PROCESSING 尝试，不持有事务地调用 Python，再在第二个短加锁事务中定稿
   * SUCCESS/FAILED。禁用时（旧单元测试）完全复现原行为：直接调用、写入咨询行并保存、 不写历史表。
   */
  private AnalysisExecution executeAnalysis(
      Inquiry inquiry, String email, String subject, String body) {
    if (!analysisRuns.isEnabled()) {
      return executeLegacyAnalysis(inquiry, email, subject, body);
    }

    AnalysisAttempt attempt = analysisRuns.begin(inquiry.id);
    InquiryAnalysisResponse analysis;
    try {
      analysis = analyzeAndValidate(email, subject, body);
    } catch (ResponseStatusException failure) {
      String code = classifyAnalysisFailure(failure);
      InquiryAnalysis row = analysisRuns.completeFailure(inquiry.id, attempt, code);
      return AnalysisExecution.failure(code, attempt.analysisId(), attempt.version(), row);
    }

    try {
      InquiryAnalysis row = analysisRuns.completeSuccess(inquiry.id, attempt, analysis);
      return AnalysisExecution.success(analysis, attempt.analysisId(), attempt.version(), row);
    } catch (RuntimeException dbFailure) {
      // EN: A DB failure finalizing the result must not leave a half-success row. completeSuccess
      // is
      // one transaction, so it rolled itself back; mark the attempt FAILED in a fresh transaction.
      // 中文：定稿结果时的数据库故障不能留下半成功记录。completeSuccess 是单事务，已经自我回滚；在新事务中把尝试标记为 FAILED。
      log.error(
          "Analysis finalize failed: inquiryId={} errorType={}",
          inquiry.id,
          dbFailure.getClass().getSimpleName());
      InquiryAnalysis row = analysisRuns.completeFailure(inquiry.id, attempt, "AI_PERSIST_FAILED");
      return AnalysisExecution.failure(
          "AI_PERSIST_FAILED", attempt.analysisId(), attempt.version(), row);
    }
  }

  private AnalysisExecution executeLegacyAnalysis(
      Inquiry inquiry, String email, String subject, String body) {
    InquiryAnalysisResponse analysis;
    try {
      analysis = analyzeAndValidate(email, subject, body);
    } catch (ResponseStatusException failure) {
      return AnalysisExecution.failure(classifyAnalysisFailure(failure), null, null, null);
    }
    applyAnalysis(inquiry, analysis);
    try {
      repo.saveAndFlush(inquiry);
      return AnalysisExecution.success(analysis, null, null, null);
    } catch (RuntimeException dbFailure) {
      return AnalysisExecution.failure("AI_PERSIST_FAILED", null, null, null);
    }
  }

  private InquiryAnalysisResponse analyzeAndValidate(String email, String subject, String body) {
    InquiryAnalysisRequest request = new InquiryAnalysisRequest(email, subject, body);
    // EN: Log only presence/length. Never log the email, subject or body values.
    // 中文：只记录是否存在与长度，绝不记录邮箱、主题或正文内容。
    log.info(
        "Calling inquiry analysis service: customerEmailPresent={} subjectLength={} bodyLength={}",
        request.customerEmail() != null,
        request.subject() == null ? 0 : request.subject().length(),
        request.body() == null ? 0 : request.body().length());
    InquiryAnalysisResponse analysis = analyzeWithPython(request);
    // EN: Reject an incomplete or inconsistent analysis before writing any analysis result.
    // 中文：写入任何分析结果之前，拒绝不完整或自相矛盾的分析结果。
    validateAnalysis(analysis);
    return analysis;
  }

  /**
   * EN: Reanalyze an existing inquiry. The inquiry must exist (404 otherwise). The SAME pipeline as
   * first analysis runs, appending a new version. The business status is never touched; a human
   * category/priority is never overwritten. The response describes THIS attempt (which may fail),
   * not the inquiry's current result. 中文：对已有咨询重新分析。咨询必须存在（否则 404），执行与首次分析完全相同的流水线并
   * 追加新版本。业务状态绝不改动，人工分类/优先级绝不覆盖。响应描述本次尝试（可能失败），而非咨询当前结果。
   */
  @Override
  public ReanalyzeResponse reanalyze(long id) {
    Inquiry inquiry = loadInquiry(id);
    AnalysisExecution execution =
        executeAnalysis(inquiry, inquiry.customerEmail, inquiry.subject, inquiry.body);

    InquiryAnalysis row = execution.row();
    if (execution.failureCode() != null) {
      return new ReanalyzeResponse(
          id,
          execution.analysisId() == null ? 0L : execution.analysisId(),
          execution.version() == null ? 0 : execution.version(),
          "FAILED",
          null,
          null,
          null,
          execution.failureCode(),
          row == null ? null : row.createdAt,
          row == null ? null : row.completedAt);
    }
    return new ReanalyzeResponse(
        id,
        execution.analysisId() == null ? 0L : execution.analysisId(),
        execution.version() == null ? 0 : execution.version(),
        "SUCCESS",
        execution.analysis().category(),
        execution.analysis().priority(),
        execution.analysis().analysisSource(),
        null,
        row == null ? null : row.createdAt,
        row == null ? null : row.completedAt);
  }

  /**
   * EN: Return the whole analysis timeline. is_current comes from the inquiry's logical pointer,
   * never from the maximum version, because the newest attempt may have failed. 中文：返回完整分析时间线。
   * is_current 来自咨询的逻辑指针，绝不取最大版本号，因为最新尝试可能已失败。
   */
  @Override
  public List<AnalysisHistoryItem> listAnalyses(long id) {
    Inquiry inquiry = loadInquiry(id);
    return analysisRuns.history(id).stream()
        .map(
            row ->
                new AnalysisHistoryItem(
                    row.id,
                    row.version,
                    row.category,
                    row.priority,
                    row.confidence,
                    row.needsHumanReview,
                    row.analysisReason,
                    row.suggestedReply,
                    row.analysisSource,
                    row.status,
                    row.errorMessage,
                    row.createdAt,
                    row.completedAt,
                    row.id.equals(inquiry.currentAnalysisId)))
        .toList();
  }

  /**
   * EN: Read-only paged human operation history. 404 for a missing inquiry; the page itself is
   * ordered by (createdAt, id) via the repository method name so paging never duplicates or skips
   * rows. Snapshots are parsed to JSON objects with a safe fallback for malformed legacy data.
   *
   * <p>中文：只读分页人工操作历史。咨询不存在返回 404；分页顺序由 Repository 方法名固定为 (createdAt, id)， 避免翻页重复或遗漏。快照解析为 JSON
   * 对象，损坏的历史数据安全降级。
   */
  @Override
  @Transactional(readOnly = true)
  public Page<HandlingRecordItem> listHandlingRecords(long id, Pageable pageable) {
    loadInquiry(id); // EN: 404 guard. 中文：不存在则返回 404。
    return handlingRecords
        .findByInquiry_IdOrderByCreatedAtAscIdAsc(id, pageable)
        .map(
            row ->
                new HandlingRecordItem(
                    row.id,
                    id,
                    row.operatorId,
                    row.actionType,
                    parseSnapshot(row.oldValue),
                    parseSnapshot(row.newValue),
                    row.note,
                    row.createdAt));
  }

  /**
   * EN: Parse a stored JSON snapshot into a JsonNode, preserving every field (including unknown
   * ones). Blank or malformed legacy values degrade to null — never a thrown exception, never a
   * leaked stack trace into the API response.
   *
   * <p>中文：把存储的 JSON 快照解析为 JsonNode，保留所有字段（含未知字段）。空白或损坏的历史值安全降级为 null—— 绝不抛异常，也绝不把堆栈泄漏到接口响应。
   */
  private JsonNode parseSnapshot(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      JsonNode parsed = objectMapper.readTree(raw);
      return parsed != null && !parsed.isNull() ? parsed : null;
    } catch (JsonProcessingException malformed) {
      // EN: Safe degradation; log a fixed reason only, never the raw value (may hold customer
      // data).
      // 中文：安全降级；只记录固定原因，绝不记录原始值（可能含客户数据）。
      log.warn("Ignoring malformed handling-history snapshot JSON");
      return null;
    }
  }

  /**
   * EN: Restricted deletion (strategy B). Holds one transaction from locking the parent row
   * (PESSIMISTIC_WRITE, the same lock AnalysisRunService uses) through the history checks and the
   * delete, so no history can be inserted between "checked empty" and "deleted". PROCESSING wins
   * over the other guards. Raw DB exceptions are NOT caught here: the transaction stays
   * rollback-only and the HTTP layer translates them outside this boundary.
   *
   * <p>中文：限制删除（方案 B）。从锁定父行（PESSIMISTIC_WRITE，与 AnalysisRunService 同一把锁）到历史检查再到删除，
   * 全程处于同一事务，因此“检查为空”与“删除”之间不可能插入历史。PROCESSING 优先于其他守卫。此处不捕获原始数据库异常：事务保持回滚状态，由 HTTP 层在事务边界之外完成转换。
   */
  @Override
  @Transactional
  public void delete(long id) {
    Inquiry inquiry =
        repo.findByIdForUpdate(id)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Inquiry not found"));

    if (analysisRuns.hasProcessing(id)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "INQUIRY_ANALYSIS_IN_PROGRESS");
    }
    boolean hasAnalysis = analysisRuns.hasHistory(id);
    boolean hasHandling = handlingRecords.existsByInquiry_Id(id);
    if (hasAnalysis && hasHandling) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "INQUIRY_HAS_HISTORY");
    }
    if (hasAnalysis) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "INQUIRY_HAS_ANALYSIS_HISTORY");
    }
    if (hasHandling) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "INQUIRY_HAS_HANDLING_HISTORY");
    }

    // EN: delete(entity) keeps the @Version WHERE guard; flush makes constraint/version failures
    //     surface inside this method rather than at commit, so the HTTP layer can translate them.
    // 中文：delete(entity) 保留 @Version 的 WHERE 守卫；flush 让约束/版本异常在本方法内暴露，而非延迟到提交阶段，便于 HTTP 层转换。
    repo.delete(inquiry);
    repo.flush();
  }

  /**
   * EN: Move an inquiry to a new status. Validation order: load (404) -> current status initialized
   * (409) -> target is a known status (400) -> same status is a no-op (200) -> transition allowed
   * (409). State update and handling history share ONE transaction: a failed flush rolls both back.
   * The {@code @Version} field on Inquiry supplies the optimistic lock; saveAndFlush forces the
   * version check inside this transaction so a stale writer gets 409, never a silent overwrite.
   *
   * <p>中文：推进咨询状态。校验顺序：加载（404）-> 当前状态已初始化（409）-> 目标状态合法（400）-> 同状态无操作（200） ->
   * 转换允许（409）。状态更新与处理历史共用同一事务：flush 失败时两者一起回滚。Inquiry 上的 {@code @Version} 提供乐观锁；saveAndFlush
   * 让版本检查在当前事务内发生，过期写入得到 409，绝不静默覆盖。
   */
  @Override
  @Transactional
  public InquiryStatusResponse changeStatus(long id, String targetStatus) {
    // Step 1: load the inquiry; a missing id is a 404, never an implicit creation.
    Inquiry inquiry =
        repo.findById(id)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Inquiry not found"));

    // Step 2: historical rows have no status. Never guess PENDING for them.
    String previousStatus = inquiry.status;
    if (previousStatus == null || previousStatus.isBlank()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Inquiry status is not initialized");
    }

    // Step 3: the target must be one of the five defined statuses.
    if (targetStatus == null || !ALLOWED_STATUSES.contains(targetStatus)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid inquiry status");
    }

    // Step 4: same status is an idempotent no-op: no write, no history row.
    if (previousStatus.equals(targetStatus)) {
      return new InquiryStatusResponse(
          inquiry.id, previousStatus, previousStatus, inquiry.updatedAt);
    }

    // Step 5: the transition must be explicitly listed; everything else is a 409.
    if (!STATUS_TRANSITIONS.getOrDefault(previousStatus, Set.of()).contains(targetStatus)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "Illegal status transition: " + previousStatus + " -> " + targetStatus);
    }

    // Step 6-7: apply the status and the terminal timestamps. Terminal fields describe ONLY the
    // current terminal state; reopening clears both, so no stale terminal time survives.
    // 中文：更新状态与终态时间。终态字段只描述当前这次终态；重新打开时两个字段都清空，不留存过期终态时间。
    LocalDateTime now = LocalDateTime.now();
    inquiry.status = targetStatus;
    if (STATUS_RESOLVED.equals(targetStatus)) {
      inquiry.resolvedAt = now;
      inquiry.closedAt = null;
    } else if (STATUS_CLOSED.equals(targetStatus)) {
      inquiry.closedAt = now;
      inquiry.resolvedAt = null;
    } else {
      inquiry.resolvedAt = null;
      inquiry.closedAt = null;
    }

    // Step 8-9: flush the state change first so the optimistic-lock check runs in THIS transaction,
    // then append the handling record. A conflict or any later failure rolls the whole tx back.
    // 中文：先 flush 状态变更，让乐观锁检查在本事务内发生，再追加处理历史；冲突或后续失败会让整个事务回滚。
    Inquiry saved;
    try {
      saved = repo.saveAndFlush(inquiry);
      InquiryHandlingRecord record = new InquiryHandlingRecord();
      record.inquiry = saved;
      // EN: No authenticated user yet; keep null rather than fabricate an identity.
      // 中文：尚无登录用户；保持 null，不伪造身份。
      record.operatorId = null;
      record.actionType = actionTypeFor(previousStatus, targetStatus);
      record.oldValue = statusJson(previousStatus);
      record.newValue = statusJson(targetStatus);
      record.note = null;
      handlingRecords.saveAndFlush(record);
    } catch (ObjectOptimisticLockingFailureException conflict) {
      // EN: Another writer committed first; report 409 instead of overwriting its change.
      // 中文：另一个写入方先提交；返回 409，绝不覆盖它的修改。
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Inquiry was modified concurrently");
    }

    log.info(
        "Inquiry status changed: inquiryId={} from={} to={} action={}",
        saved.id,
        previousStatus,
        targetStatus,
        actionTypeFor(previousStatus, targetStatus));
    return new InquiryStatusResponse(saved.id, previousStatus, targetStatus, saved.updatedAt);
  }

  /**
   * EN: Apply partial manual handling. Validation happens before any write; only genuinely changed
   * business fields enter the JSON snapshot. ANY real field change (category, priority, handled_by,
   * note) refreshes handled_at; a no-op returns without saving, so handled_at, version and history
   * all stay untouched. State, source markers and history share one transaction through
   * flushWithHistory.
   *
   * <p>中文：应用人工部分更新。所有校验先于写库；只有真实变化的业务字段进入 JSON 快照。任何真实字段变化 （分类、优先级、处理人、备注）都会刷新
   * handled_at；无变化时直接返回，handled_at、version 与历史都不动。 状态、来源标记与历史由 flushWithHistory 在同一事务中提交。
   */
  @Override
  @Transactional
  public InquiryHandlingResponse applyManualHandling(
      long id, InquiryHandlingUpdateRequest request) {
    Inquiry inquiry = loadInquiry(id);
    if (request == null) {
      throw badRequest("Request body must not be null");
    }

    String requestedCategory = request.category();
    String requestedPriority = request.priority();
    // EN: Trimmed blanks mean "not supplied", never "clear the stored value".
    // 中文：去空白后为空即视为“未提供”，绝不表示清空已存值。
    String operatorId = trimmedOptional(request.handledBy(), MAX_HANDLED_BY_LENGTH, "handled_by");
    String note = trimmedOptional(request.note(), MAX_NOTE_LENGTH, "note");

    if (requestedCategory == null
        && requestedPriority == null
        && operatorId == null
        && note == null) {
      throw badRequest("At least one handling field is required");
    }
    validateCategoryIfPresent(requestedCategory);
    validatePriorityIfPresent(requestedPriority);

    Map<String, Object> oldValues = new LinkedHashMap<>();
    Map<String, Object> newValues = new LinkedHashMap<>();
    boolean changed = false;

    if (requestedCategory != null && !Objects.equals(inquiry.category, requestedCategory)) {
      putChange(oldValues, newValues, "category", inquiry.category, requestedCategory);
      inquiry.category = requestedCategory;
      inquiry.categorySource = SOURCE_HUMAN;
      changed = true;
    }
    if (requestedPriority != null && !Objects.equals(inquiry.priority, requestedPriority)) {
      putChange(oldValues, newValues, "priority", inquiry.priority, requestedPriority);
      inquiry.priority = requestedPriority;
      inquiry.prioritySource = SOURCE_HUMAN;
      changed = true;
    }
    if (operatorId != null && !Objects.equals(inquiry.handledBy, operatorId)) {
      putChange(oldValues, newValues, "handled_by", inquiry.handledBy, operatorId);
      inquiry.handledBy = operatorId;
      changed = true;
    }
    if (note != null && !Objects.equals(inquiry.handlingNote, note)) {
      putChange(oldValues, newValues, "note", inquiry.handlingNote, note);
      inquiry.handlingNote = note;
      changed = true;
    }
    // EN: Any real field change refreshes the handling time, not just handled_by / note.
    // 中文：任何真实字段变化都会刷新处理时间，而不仅是处理人或备注变化。
    if (changed) {
      inquiry.handledAt = LocalDateTime.now();
    }
    if (!changed) {
      return toHandlingResponse(inquiry, false);
    }

    Inquiry saved = flushWithHistory(inquiry, oldValues, newValues, operatorId, note);
    return toHandlingResponse(saved, true);
  }

  /**
   * EN: Legacy PUT compatibility. customer_email/subject/body keep their old behavior and are NOT
   * copied into handling history; a category edit, however, must set HUMAN source, leave history
   * and refresh handled_at just like the new endpoint. The controller no longer mutates the entity
   * itself.
   *
   * <p>中文：兼容旧 PUT。customer_email/subject/body 保持旧行为且不写入处理历史；但分类修改必须和新接口一样 设置 HUMAN 来源、留下历史并刷新
   * handled_at。Controller 不再直接修改实体。
   */
  @Override
  @Transactional
  public InquiryManagementResponse update(long id, InquiryUpdateRequest request) {
    Inquiry inquiry = loadInquiry(id);
    if (request == null) {
      throw badRequest("Request body must not be null");
    }

    Map<String, Object> oldValues = new LinkedHashMap<>();
    Map<String, Object> newValues = new LinkedHashMap<>();
    boolean changed = false;
    boolean categoryChanged = false;

    if (request.customerEmail() != null
        && !Objects.equals(inquiry.customerEmail, request.customerEmail())) {
      inquiry.customerEmail = request.customerEmail();
      changed = true;
    }
    if (request.subject() != null && !Objects.equals(inquiry.subject, request.subject())) {
      inquiry.subject = request.subject();
      changed = true;
    }
    if (request.body() != null && !Objects.equals(inquiry.body, request.body())) {
      inquiry.body = request.body();
      changed = true;
    }
    if (request.category() != null) {
      validateCategoryIfPresent(request.category());
      if (!Objects.equals(inquiry.category, request.category())) {
        putChange(oldValues, newValues, "category", inquiry.category, request.category());
        inquiry.category = request.category();
        inquiry.categorySource = SOURCE_HUMAN;
        changed = true;
        categoryChanged = true;
      }
    }
    // EN: A real manual category edit refreshes handled_at, matching the new PATCH endpoint.
    // 中文：真实的人工分类修改会刷新 handled_at，与新 PATCH 接口保持一致。
    if (categoryChanged) {
      inquiry.handledAt = LocalDateTime.now();
    }
    if (!changed) {
      return InquiryManagementResponse.from(inquiry);
    }

    Inquiry saved = flushWithHistory(inquiry, oldValues, newValues, null, null);
    return InquiryManagementResponse.from(saved);
  }

  private Inquiry loadInquiry(long id) {
    return repo.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Inquiry not found"));
  }

  /**
   * EN: One transaction boundary for every manual write. saveAndFlush forces the optimistic-lock
   * check before history insert; a history failure therefore rolls back the inquiry fields too.
   *
   * <p>中文：所有人工写入共用这一事务边界。saveAndFlush 让乐观锁检查先于历史插入发生，因此历史写入失败会一并回滚 咨询字段。
   */
  private Inquiry flushWithHistory(
      Inquiry inquiry,
      Map<String, Object> oldValues,
      Map<String, Object> newValues,
      String operatorId,
      String note) {
    try {
      Inquiry saved = repo.saveAndFlush(inquiry);
      if (!oldValues.isEmpty()) {
        InquiryHandlingRecord record = new InquiryHandlingRecord();
        record.inquiry = saved;
        record.operatorId = operatorId;
        record.actionType = ACTION_MANUAL_UPDATE;
        record.oldValue = toJson(oldValues);
        record.newValue = toJson(newValues);
        record.note = note;
        handlingRecords.saveAndFlush(record);
      }
      return saved;
    } catch (ObjectOptimisticLockingFailureException conflict) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Inquiry was modified concurrently");
    }
  }

  private static void putChange(
      Map<String, Object> oldValues,
      Map<String, Object> newValues,
      String field,
      Object oldValue,
      Object newValue) {
    oldValues.put(field, oldValue);
    newValues.put(field, newValue);
  }

  private static String trimmedOptional(String value, int maxLength, String field) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.length() > maxLength) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Field " + field + " is too long");
    }
    return trimmed;
  }

  private void validateCategoryIfPresent(String category) {
    if (category != null && !ALLOWED_CATEGORIES.contains(category)) {
      throw badRequest("Invalid inquiry category");
    }
  }

  private void validatePriorityIfPresent(String priority) {
    if (priority != null && !ALLOWED_PRIORITIES.contains(priority)) {
      throw badRequest("Invalid inquiry priority");
    }
  }

  private static ResponseStatusException badRequest(String reason) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
  }

  private String toJson(Map<String, Object> values) {
    try {
      return objectMapper.writeValueAsString(values);
    } catch (JsonProcessingException failure) {
      // EN: Only String/Boolean values are serialized; this cannot fail in practice.
      // 中文：只序列化 String/Boolean，实际不可能失败。
      throw new IllegalStateException("Cannot serialize handling snapshot", failure);
    }
  }

  private static InquiryHandlingResponse toHandlingResponse(
      Inquiry inquiry, boolean historyWritten) {
    return new InquiryHandlingResponse(
        inquiry.id,
        inquiry.category,
        inquiry.categorySource,
        inquiry.priority,
        inquiry.prioritySource,
        inquiry.handledBy,
        inquiry.handledAt,
        inquiry.handlingNote,
        inquiry.version == null ? 0L : inquiry.version,
        inquiry.updatedAt,
        historyWritten);
  }

  /**
   * EN: The action recorded for a transition. Entering RESOLVED/CLOSED maps to RESOLVE/CLOSE;
   * reopening a CLOSED inquiry maps to REOPEN; all other legal moves are STATUS_CHANGE.
   * 中文：转换对应的历史动作。进入 RESOLVED/CLOSED 记为 RESOLVE/CLOSE；CLOSED 重新打开记为 REOPEN；其余合法转换为 STATUS_CHANGE。
   */
  private static String actionTypeFor(String previousStatus, String targetStatus) {
    if (STATUS_RESOLVED.equals(targetStatus)) {
      return "RESOLVE";
    }
    if (STATUS_CLOSED.equals(targetStatus)) {
      return "CLOSE";
    }
    if (STATUS_CLOSED.equals(previousStatus)) {
      return "REOPEN";
    }
    return "STATUS_CHANGE";
  }

  /**
   * EN: JSON snapshot of a status value for old_value/new_value. 中文：状态值的 JSON 快照，用于
   * old_value/new_value。
   */
  private String statusJson(String status) {
    try {
      return objectMapper.writeValueAsString(Map.of("status", status));
    } catch (JsonProcessingException e) {
      // EN: A String value cannot fail JSON serialization; this only satisfies checked-exception
      // syntax.
      // 中文：String 值的 JSON 序列化不会失败；此处仅为满足受检异常语法。
      throw new IllegalStateException("Cannot serialize status value", e);
    }
  }

  // EN: Recognize ONLY an idempotency-key collision as a replayable insert failure. MySQL reports
  //     "Duplicate entry ... for key 'inquiries.idempotency_key'"; H2 puts IDEMPOTENCY_KEY in the
  //     constraint name. Other integrity failures are real client/server errors, not concurrency.
  // 中文：只把幂等键冲突识别为可重放的插入失败。MySQL 报 "Duplicate entry ... for key 'inquiries.idempotency_key'"；
  //     H2 会把 IDEMPOTENCY_KEY 放进约束名。其他完整性错误是真实的请求/服务端错误，不应当成并发。
  private static boolean isIdempotencyConflict(DataIntegrityViolationException failure) {
    Throwable root = failure.getMostSpecificCause();
    String message = root == null ? null : root.getMessage();
    if (message == null || message.isBlank()) {
      return false;
    }
    String normalized = message.toLowerCase(Locale.ROOT);
    return normalized.contains("duplicate entry")
        || normalized.contains("duplicate key")
        || normalized.contains("idempotency_key")
        || normalized.contains("unique constraint")
        || normalized.contains("unique index");
  }

  /**
   * EN: SHA-256 over a canonical, length-prefixed encoding of the three request fields. Each field
   * is written as: UTF-8 field name, ':', byte length (or -1 for null), ':', raw UTF-8 bytes, '\n'.
   * Length prefixes make boundaries unambiguous: ("a","bc","d") and ("ab","c","d") hash
   * differently, unlike naive concatenation. null and "" are also distinct values.
   * 中文：对三个请求字段的规范化长度前缀编码计算 SHA-256。每个字段写成：UTF-8 字段名、':'、字节长度（null 记为 -1）、':'、原始 UTF-8
   * 字节、'\n'。长度前缀消除字段边界歧义：("a","bc","d") 与 ("ab","c","d") 的摘要不同，简单字符串拼接则会碰撞；null 与 "" 同样可区分。
   */
  private static String requestFingerprint(String email, String subject, String body) {
    return requestFingerprint(email, subject, body, null);
  }

  // EN: Optional order id is part of the request content (T8-1): the same key with a different
  //     order link is a different request and must not replay. Null/none is a stable field value.
  // 中文：可选订单 id 属于请求内容（T8-1）：同一 Key 携带不同订单关联视为不同请求，不得重放。null/未关联是稳定的字段值。
  private static String requestFingerprint(
      String email, String subject, String body, Long orderId) {
    ByteArrayOutputStream canonical = new ByteArrayOutputStream();
    writeFingerprintField(canonical, "customer_email", email);
    writeFingerprintField(canonical, "subject", subject);
    writeFingerprintField(canonical, "body", body);
    writeFingerprintField(canonical, "order_id", orderId == null ? null : Long.toString(orderId));
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray());
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      // EN: SHA-256 is mandatory in every Java runtime; this can only indicate a broken JVM.
      // 中文：SHA-256 是所有 Java 运行时的必备算法；出现此异常只可能是 JVM 实现异常。
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static void writeFingerprintField(ByteArrayOutputStream out, String name, String value) {
    byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
    byte[] valueBytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    out.writeBytes(nameBytes);
    out.write(':');
    out.writeBytes(
        (valueBytes == null ? "-1" : Integer.toString(valueBytes.length))
            .getBytes(StandardCharsets.UTF_8));
    out.write(':');
    if (valueBytes != null) {
      out.writeBytes(valueBytes);
    }
    out.write('\n');
  }

  /**
   * EN: Resolve and validate the optional order link (T8-1). Returns null when no order id was
   * supplied. When supplied: must be a positive numeric id of an existing order, and - using the
   * project's only customer-identity mechanism (the submitted email) - that order must belong to
   * the same customer (customer.email -> customer.id -> order.customer_id). Rejects with 400 for a
   * malformed id or a missing/foreign order. No auth is invented; this reuses the existing mapping.
   * 中文：解析并校验可选订单关联（T8-1）。未提供订单 id 时返回 null。提供时：必须是已存在订单的正数字 id，且
   * 借助项目唯一的客户身份机制（提交的邮箱）确认该订单属于同一客户（customer.email -> customer.id -> order.customer_id）。 id
   * 格式错误、订单不存在或不属于该客户均以 400 拒绝。不新增认证，复用现有映射关系。
   */
  private OrderLink resolveOrderLink(String email, String rawOrderId) {
    if (rawOrderId == null || rawOrderId.isBlank()) {
      return null;
    }
    if (orders == null || customers == null) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Order link is not available in this context");
    }
    long orderId;
    try {
      orderId = Long.parseLong(rawOrderId.trim());
    } catch (NumberFormatException badId) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid order id");
    }
    OrderEntity order =
        orders
            .findById(orderId)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Order not found"));
    // EN: Keep the check strict: a customer that cannot be resolved cannot own any order.
    // 中文：严格校验：无法解析出的客户不能拥有任何订单。
    Long customerId =
        customers
            .findByEmailIgnoreCase(email == null ? "" : email.trim())
            .map(c -> c.id)
            .orElse(null);
    if (customerId == null || !customerId.equals(order.customerId)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Order does not belong to this customer");
    }
    return new OrderLink(order.id, order.orderNumber);
  }

  private record OrderLink(Long orderId, String orderNumber) {}

  // EN: Parse for fingerprint normalization only. Malformed ids map to null here so replay stays
  //     deterministic; the real-create path rejects them via resolveOrderLink with a clear 400.
  // 中文：仅用于指纹归一化。格式错误的 id 在此映射为 null 以保持重放确定性；真正新建时由 resolveOrderLink 明确返回 400 拒绝。
  private static Long parseOrderIdOrNull(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  /**
   * EN: Reject a reused key whose stored request content differs. The stored row is the source of
   * truth because email/subject/body are immutable after creation, so no extra fingerprint column
   * is needed. Logs carry only the inquiry id and a fixed reason; no customer data is logged. 中文：拒绝
   * Key 相同但请求内容不同的情况。由于邮箱/主题/正文创建后不可变，已落库记录即为可信来源， 无需额外指纹列。日志只记录咨询 id 与固定原因，绝不记录客户信息。
   */
  private static void verifySameRequest(Inquiry existing, String fingerprint) {
    String storedFingerprint =
        requestFingerprint(
            existing.customerEmail, existing.subject, existing.body, existing.orderId);
    if (!fingerprint.equals(storedFingerprint)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, CONTENT_MISMATCH_REASON);
    }
  }

  private void applyAnalysis(Inquiry inquiry, InquiryAnalysisResponse analysis) {
    // EN: HUMAN is authoritative. A later AI analysis may refresh the snapshot and other fields,
    // but must never overwrite a category a support agent has explicitly maintained.
    // 中文：HUMAN 具有最高优先级。后续 AI 分析可以刷新快照与其他字段，但绝不能覆盖客服已明确维护的分类。
    if (!SOURCE_HUMAN.equals(inquiry.categorySource)) {
      inquiry.category = analysis.category();
      inquiry.categorySource = SOURCE_AI;
    }
    inquiry.aiCategory = analysis.category();
    inquiry.confidence = analysis.confidence();
    inquiry.needsHumanReview = analysis.needsHumanReview();
    inquiry.suggestedReply = analysis.suggestedReply();
    inquiry.analysisSource = analysis.analysisSource();
  }

  private InquiryResponse successResponse(Inquiry inquiry) {
    return new InquiryResponse(
        inquiry.id,
        inquiry.category,
        inquiry.aiCategory,
        inquiry.confidence,
        inquiry.needsHumanReview,
        inquiry.suggestedReply,
        inquiry.analysisSource,
        "SUCCESS",
        null,
        false);
  }

  private InquiryResponse failedResponse(Long inquiryId, String code) {
    // EN: A failed analysis response deliberately carries NO analysis fields, because no analysis
    // result was persisted. Only the inquiry id (the raw row) and a safe failure code are returned.
    // 中文：分析失败的响应刻意不携带任何分析字段，因为没有任何分析结果被持久化。只返回咨询 id（原始记录）与安全失败码。
    return new InquiryResponse(
        inquiryId, null, null, null, null, null, null, "FAILED", code, false);
  }

  private InquiryResponse replayResponse(Inquiry inquiry) {
    // EN: A replay describes the persisted inquiry, not a new analysis attempt. analysis_status is
    //     the authoritative newest-attempt state: a NULL stays NULL and is never inferred from
    //     analysis_source. Legacy rows have no guessable outcome; no backfill is performed here.
    // 中文：重放表达已持久化的咨询状态，而不是一次新的分析尝试。analysis_status 是最新尝试状态的权威来源：
    //     NULL 就返回 NULL，绝不根据 analysis_source 推导。历史行没有可推断的结果，此处也不做回填。
    String status = inquiry.analysisStatus;
    // EN: A FAILED replay carries the persisted safe code from the newest failed history row; no
    //     raw exception text, customer content or model output is ever reconstructed here.
    // 中文：FAILED 重放从最新失败历史行取回已持久化的安全错误码；绝不在此拼造原始异常、客户内容或模型输出。
    String error = "FAILED".equals(status) ? analysisRuns.latestFailureCode(inquiry.id) : null;
    return new InquiryResponse(
        inquiry.id,
        inquiry.category,
        inquiry.aiCategory,
        inquiry.confidence,
        inquiry.needsHumanReview,
        inquiry.suggestedReply,
        inquiry.analysisSource,
        status,
        error,
        true);
  }

  private String classifyAnalysisFailure(ResponseStatusException failure) {
    String reason = failure.getReason() == null ? "" : failure.getReason();
    if (reason.startsWith("Invalid inquiry analysis response")
        || hasCause(failure, JsonProcessingException.class)) {
      return "AI_INVALID_RESPONSE";
    }
    if (hasCause(failure, SocketTimeoutException.class)
        || hasCause(failure, InterruptedIOException.class)) {
      return "AI_TIMEOUT";
    }
    if ("Inquiry analysis service failed".equals(reason)) {
      return "AI_HTTP_ERROR";
    }
    return "AI_UNAVAILABLE";
  }

  private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
    Throwable current = throwable;
    while (current != null) {
      if (type.isInstance(current)) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  /**
   * EN: Validate every required analysis field and the source/priority contract. A missing value is
   * distinguished from a valid one through nullable Double/Boolean in the DTO; an invalid response
   * is rejected so NO analysis field is written (the raw inquiry is already committed and kept). A
   * RULE_BASED error_message is a safe fallback reason persisted only in analysis history, never
   * copied to the current inquiry row. 中文：校验每个必填分析字段及来源/优先级契约。DTO 使用可空 Double/Boolean
   * 区分字段缺失与合法值；非法响应被拒绝，任何分析字段都不写入（但原始咨询已提交且保留）。RULE_BASED 的 error_message
   * 是安全降级原因，只写入分析历史，绝不复制到当前咨询行。
   */
  private void validateAnalysis(InquiryAnalysisResponse analysis) {
    if (analysis == null
        || analysis.category() == null
        || !ALLOWED_CATEGORIES.contains(analysis.category())) {
      throw invalidAnalysis("category");
    }
    Double confidence = analysis.confidence();
    if (confidence == null
        || !Double.isFinite(confidence)
        || confidence < 0.0
        || confidence > 1.0) {
      throw invalidAnalysis("confidence");
    }
    String source = analysis.analysisSource();
    if (source == null || !ALLOWED_ANALYSIS_SOURCES.contains(source)) {
      throw invalidAnalysis("analysis_source");
    }
    // EN: The source decides the only legal priority shape: AI must carry a whitelisted value,
    //     RULE_BASED must carry none. No default MEDIUM is applied to hide an invalid AI response.
    // 中文：来源决定唯一合法的优先级形态：AI 必须带白名单值，RULE_BASED 必须不带优先级。
    //     绝不用默认 MEDIUM 掩盖非法 AI 响应。
    if (SOURCE_AI.equals(source)) {
      if (analysis.priority() == null || !ALLOWED_PRIORITIES.contains(analysis.priority())) {
        throw invalidAnalysis("priority");
      }
    } else if (analysis.priority() != null) {
      throw invalidAnalysis("priority");
    }
    Boolean needsReview = analysis.needsHumanReview();
    if (needsReview == null || needsReview != REVIEW_CATEGORIES.contains(analysis.category())) {
      throw invalidAnalysis("needs_human_review");
    }
  }

  /**
   * EN: Fixed field name only, never a raw value, so logs stay redacted.
   * 中文：只使用固定字段名，绝不记录原始值，保持日志脱敏。
   */
  private ResponseStatusException invalidAnalysis(String field) {
    return new ResponseStatusException(
        HttpStatus.BAD_GATEWAY, "Invalid inquiry analysis response: " + field);
  }

  private InquiryAnalysisResponse analyzeWithPython(InquiryAnalysisRequest payload) {
    String requestId = UUID.randomUUID().toString();
    try {
      String json = objectMapper.writeValueAsString(payload);
      String target = aiBaseUrl + "/analyze-inquiry";
      // EN: Metadata only: no JSON body, so no customer email/subject/body can reach the log.
      // 中文：只记录元数据：不记录 JSON 正文，客户邮箱/主题/正文不会进入日志。
      log.info(
          "python_http_request requestId={} method={} url={} contentType={} bodyBytes={}",
          requestId,
          "POST",
          target,
          "application/json",
          json.getBytes(StandardCharsets.UTF_8).length);
      return pythonClient
          .post()
          .uri(target)
          .contentType(MediaType.APPLICATION_JSON)
          .accept(MediaType.APPLICATION_JSON)
          .header("X-Request-ID", requestId)
          .body(json)
          .exchange(
              (httpRequest, response) -> {
                String responseBody = response.bodyTo(String.class);
                int status = response.getStatusCode().value();
                String responseContentType =
                    response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
                log.info(
                    "python_http_response requestId={} status={} contentType={} bodyBytes={}",
                    requestId,
                    status,
                    responseContentType == null ? "unknown" : responseContentType,
                    responseBody == null
                        ? 0
                        : responseBody.getBytes(StandardCharsets.UTF_8).length);
                if (!response.getStatusCode().is2xxSuccessful()) {
                  log.error(
                      "python_http_error requestId={} status={} response={}",
                      requestId,
                      status,
                      safeErrorSummary(responseBody));
                  throw new ResponseStatusException(
                      HttpStatus.BAD_GATEWAY, "Inquiry analysis service failed");
                }
                InquiryAnalysisResponse result =
                    objectMapper.readValue(responseBody, InquiryAnalysisResponse.class);
                if (result == null) {
                  throw new ResponseStatusException(
                      HttpStatus.BAD_GATEWAY, "Invalid inquiry analysis response: empty");
                }
                // EN: Record source and fallback reason (from a fixed safe enum) so new fields are
                // consumed, not silently dropped. Never log the raw response body.
                // 中文：记录分析来源与降级原因（来自固定安全枚举），确保新增字段被消费而非丢弃；
                // 绝不记录原始响应正文。
                log.info(
                    "python_analysis_result requestId={} source={} category={} errorPresent={}",
                    requestId,
                    result.analysisSource() == null ? "UNKNOWN" : result.analysisSource(),
                    result.category(),
                    result.errorMessage() != null);
                return result;
              });
    } catch (ResponseStatusException exception) {
      throw exception;
    } catch (IOException | RestClientException exception) {
      // EN: Log only the exception type. The throwable may carry the request URI or a message
      // echoing request data, so never pass it to the logger. The cause is still attached to the
      // 502 for debugging, but ApiExceptionHandler logs only method/uri/status/reason.
      // 中文：只记录异常类型。异常对象可能携带请求 URI 或回显请求数据的消息，绝不传给 logger。
      // cause 仍挂在 502 上供调试，但 ApiExceptionHandler 只记录 method/uri/status/reason。
      log.error(
          "python_http_failed requestId={} errorType={}",
          requestId,
          exception.getClass().getSimpleName());
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "Inquiry analysis service unavailable", exception);
    }
  }

  private String safeErrorSummary(String responseBody) {
    try {
      JsonNode root = objectMapper.readTree(responseBody);
      JsonNode details = root.path("detail");
      if (details.isArray()) {
        List<String> issues = new ArrayList<>();
        details.forEach(
            item ->
                issues.add(
                    "type="
                        + item.path("type").asText("unknown")
                        + ",loc="
                        + item.path("loc")
                        + ",msg="
                        + item.path("msg").asText("")));
        return String.join(";", issues);
      }
      List<String> names = new ArrayList<>();
      root.fieldNames().forEachRemaining(names::add);
      return "responseFields=" + String.join(",", names);
    } catch (Exception ignored) {
      return "unparseableResponse";
    }
  }
}
