package com.orderai.workbench.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * EN: One customer support conversation. The inquiry link is a logical reference: T9 reuses the
 * legacy inquiry, its analysis history and its manual-handling records without adding a cascade.
 *
 * <p>中文：一次客户客服会话。inquiry 关联是逻辑引用：T9 复用既有咨询、分析历史与人工处理记录，但不引入级联关系。
 */
@Entity
@Table(
    name = "chat_sessions",
    indexes = {
      @Index(name = "idx_chat_sessions_email", columnList = "customer_email"),
      @Index(name = "idx_chat_sessions_updated", columnList = "updated_at")
    })
@Check(
    name = "chk_chat_session_enums",
    constraints =
        "status IN ('ACTIVE','WAITING_HUMAN','RESOLVED','CLOSED') "
            + "AND (analysis_status IS NULL OR analysis_status IN ('PENDING','PROCESSING','SUCCESS','FAILED')) "
            + "AND (priority IS NULL OR priority IN ('LOW','MEDIUM','HIGH','URGENT'))")
public class ChatSession {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  public Long id;

  @Column(name = "customer_email", nullable = false)
  public String customerEmail;

  @Column(name = "title", nullable = false, length = 200)
  public String title;

  @Column(name = "status", nullable = false, length = 32)
  public String status;

  @Column(name = "order_id")
  public Long orderId;

  @Column(name = "order_number", length = 80)
  public String orderNumber;

  @Column(name = "inquiry_id")
  public Long inquiryId;

  @Column(name = "analysis_status", length = 16)
  public String analysisStatus;

  @Column(name = "category", length = 40)
  public String category;

  @Column(name = "priority", length = 16)
  public String priority;

  @Column(name = "category_source", length = 16)
  public String categorySource;

  @Column(name = "priority_source", length = 16)
  public String prioritySource;

  @CreationTimestamp
  @Column(name = "created_at", nullable = false, updatable = false)
  public LocalDateTime createdAt;

  @UpdateTimestamp
  @Column(
      name = "updated_at",
      nullable = false,
      columnDefinition = "TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP")
  public LocalDateTime updatedAt;

  @Column(name = "last_message_at")
  public LocalDateTime lastMessageAt;

  @Version
  @Column(name = "version", nullable = false)
  public Long version;

  protected ChatSession() {}

  public ChatSession(String customerEmail, String title, String status) {
    this.customerEmail = customerEmail;
    this.title = title;
    this.status = status;
  }
}
