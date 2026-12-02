package com.orderai.workbench.repository;

import com.orderai.workbench.entity.InquiryHandlingRecord;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface InquiryHandlingRecordRepository
    extends JpaRepository<InquiryHandlingRecord, Long> {
  /** EN: Handling timeline, oldest first. 中文：人工处理时间线，按时间升序。 */
  List<InquiryHandlingRecord> findByInquiry_IdOrderByCreatedAtAsc(Long inquiryId);

  /**
   * EN: Paged handling timeline with a stable tie-breaker. created_at can collide within the same
   * clock tick, so id is the second sort key to avoid duplicates/gaps across pages.
   *
   * <p>中文：带稳定次级排序的分页处理时间线。created_at 可能在同一时刻重复，故以 id 作为第二排序键， 避免翻页时记录重复或遗漏。
   */
  Page<InquiryHandlingRecord> findByInquiry_IdOrderByCreatedAtAscIdAsc(
      Long inquiryId, Pageable pageable);

  /**
   * EN: Existence check for deletion guards: true when ANY manual handling history row exists. An
   * exists query keeps the delete path from loading history entities.
   * 中文：删除守卫用的存在性检查：只要存在任意人工处理历史行即为 true。exists 查询避免删除路径加载历史实体。
   */
  boolean existsByInquiry_Id(Long inquiryId);
}
