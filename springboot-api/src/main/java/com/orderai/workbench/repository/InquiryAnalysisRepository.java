package com.orderai.workbench.repository;

import com.orderai.workbench.entity.InquiryAnalysis;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface InquiryAnalysisRepository extends JpaRepository<InquiryAnalysis, Long> {
  /** EN: Find one analysis version of an inquiry. 中文：查询某咨询的一个分析版本。 */
  Optional<InquiryAnalysis> findByInquiry_IdAndVersion(Long inquiryId, Integer version);

  /** EN: Full analysis timeline, oldest first. 中文：完整分析时间线，按版本升序。 */
  List<InquiryAnalysis> findByInquiry_IdOrderByVersionAsc(Long inquiryId);

  /**
   * EN: Highest version already used by an inquiry; null when no analysis exists yet. Called while
   * the inquiry row is locked. 中文：某咨询已用的最大版本号；尚无分析时返回 null。在咨询行加锁期间调用。
   */
  @Query("select max(a.version) from InquiryAnalysis a where a.inquiry.id = :inquiryId")
  Integer findMaxVersionByInquiryId(@Param("inquiryId") Long inquiryId);

  /**
   * EN: Newest FAILED attempt of an inquiry, used to return the persisted safe code on idempotency
   * replay. The main row's analysis_status remains the status authority; this query only supplies
   * the error code. 中文：某咨询最新的一条 FAILED 尝试，用于幂等重放时返回已持久化的安全错误码。状态权威仍是主表 analysis_status，此查询只负责取错误码。
   */
  Optional<InquiryAnalysis> findFirstByInquiry_IdAndStatusOrderByVersionDesc(
      Long inquiryId, String status);

  /**
   * EN: Existence check for deletion guards: true when ANY analysis history row exists, including
   * PROCESSING. Uses a count/exists query so the delete path never loads history entities.
   * 中文：删除守卫用的存在性检查：只要存在任意分析历史行（含 PROCESSING）即为 true。使用 exists 查询，删除路径不加载历史实体。
   */
  boolean existsByInquiry_Id(Long inquiryId);

  /**
   * EN: True when an analysis attempt is still PROCESSING. Called while the inquiry row is locked.
   * 中文：是否存在仍在 PROCESSING 的分析尝试。在咨询行加锁期间调用。
   */
  boolean existsByInquiry_IdAndStatus(Long inquiryId, String status);
}
