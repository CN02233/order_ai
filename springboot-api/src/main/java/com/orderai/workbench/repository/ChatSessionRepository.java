package com.orderai.workbench.repository;

import com.orderai.workbench.entity.ChatSession;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChatSessionRepository
    extends JpaRepository<ChatSession, Long>, JpaSpecificationExecutor<ChatSession> {

  List<ChatSession> findByCustomerEmailIgnoreCaseOrderByLastMessageAtDesc(String customerEmail);

  Page<ChatSession> findByCustomerEmailIgnoreCase(String customerEmail, Pageable pageable);

  /** EN: Short locked read for status transitions and sequence allocation. 中文：用于状态流转与序号分配的短加锁读取。 */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from ChatSession s where s.id = :id")
  Optional<ChatSession> findByIdForUpdate(@Param("id") Long id);
}
