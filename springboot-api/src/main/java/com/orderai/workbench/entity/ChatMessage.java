package com.orderai.workbench.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;

/**
 * EN: Append-only chat message. `sequence` is the stable per-session ordering key; message ids are
 * global and must never be used to infer conversation order.
 *
 * <p>中文：只追加的聊天消息。sequence 是会话内稳定排序键；消息 id 是全局主键，绝不用于推断会话顺序。
 */
@Entity
@Table(
    name = "chat_messages",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uq_chat_messages_sequence",
            columnNames = {"session_id", "sequence"}),
    indexes =
        @Index(name = "idx_chat_messages_session_created", columnList = "session_id, created_at"))
@Check(
    name = "chk_chat_message_enums",
    constraints =
        "sender_type IN ('CUSTOMER','AI','HUMAN','SYSTEM') "
            + "AND message_type IN ('TEXT','INTENT','STATUS','ERROR') "
            + "AND processing_status IN ('PENDING','SUCCESS','FAILED')")
public class ChatMessage {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  public Long id;

  @Column(name = "session_id", nullable = false)
  public Long sessionId;

  @Column(name = "sequence", nullable = false)
  public Long sequence;

  @Column(name = "sender_type", nullable = false, length = 16)
  public String senderType;

  @Column(name = "message_type", nullable = false, length = 16)
  public String messageType;

  @Column(name = "content", columnDefinition = "TEXT")
  public String content;

  @Column(name = "processing_status", nullable = false, length = 16)
  public String processingStatus;

  @Column(name = "error_code", length = 64)
  public String errorCode;

  @Column(name = "analysis_id")
  public Long analysisId;

  @CreationTimestamp
  @Column(name = "created_at", nullable = false, updatable = false)
  public LocalDateTime createdAt;

  protected ChatMessage() {}

  public ChatMessage(
      Long sessionId,
      Long sequence,
      String senderType,
      String messageType,
      String content,
      String processingStatus) {
    this.sessionId = sessionId;
    this.sequence = sequence;
    this.senderType = senderType;
    this.messageType = messageType;
    this.content = content;
    this.processingStatus = processingStatus;
  }
}
