package com.orderai.workbench.repository;

import com.orderai.workbench.entity.ChatMessage;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

  List<ChatMessage> findBySessionIdOrderBySequenceAsc(Long sessionId);

  Page<ChatMessage> findBySessionId(Long sessionId, Pageable pageable);

  Optional<ChatMessage> findTopBySessionIdOrderBySequenceDesc(Long sessionId);

  Optional<ChatMessage> findTopBySessionIdAndSenderTypeOrderBySequenceDesc(
      Long sessionId, String senderType);

  Optional<ChatMessage> findBySessionIdAndSequence(Long sessionId, Long sequence);

  long countBySessionId(Long sessionId);
}
