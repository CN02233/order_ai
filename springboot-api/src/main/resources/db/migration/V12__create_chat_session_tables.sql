-- V12: create the chat session and message tables for T9.
-- EN: One chat session keeps a logical bridge to a legacy inquiry so existing analysis history
--     and manual-handling records stay reusable. No physical FK is added to inquiries or
--     inquiry_analysis: chat history has its own lifecycle and must not be cascade-deleted.
-- 中文：为 T9 创建会话与消息表。会话通过逻辑字段桥接到既有咨询，使现有分析历史与人工处理记录继续可复用。
--     不向 inquiries / inquiry_analysis 增加物理外键：聊天数据有独立生命周期，不应被级联删除。

CREATE TABLE chat_sessions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  customer_email VARCHAR(255) NOT NULL,
  title VARCHAR(200) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
  order_id BIGINT NULL,
  order_number VARCHAR(80) NULL,
  inquiry_id BIGINT NULL,
  analysis_status VARCHAR(16) NULL,
  category VARCHAR(40) NULL,
  priority VARCHAR(16) NULL,
  category_source VARCHAR(16) NULL,
  priority_source VARCHAR(16) NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  last_message_at TIMESTAMP NULL,
  version BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT chk_chat_sessions_status CHECK (status IN
    ('ACTIVE','WAITING_HUMAN','RESOLVED','CLOSED')),
  CONSTRAINT chk_chat_sessions_analysis_status CHECK (analysis_status IS NULL OR analysis_status IN
    ('PENDING','PROCESSING','SUCCESS','FAILED')),
  CONSTRAINT chk_chat_sessions_priority CHECK (priority IS NULL OR priority IN
    ('LOW','MEDIUM','HIGH','URGENT')),
  CONSTRAINT chk_chat_sessions_source CHECK (
    (category_source IS NULL OR category_source IN ('AI','HUMAN'))
    AND (priority_source IS NULL OR priority_source IN ('AI','HUMAN')))
);

CREATE INDEX idx_chat_sessions_email ON chat_sessions(customer_email);
CREATE INDEX idx_chat_sessions_updated ON chat_sessions(updated_at);

CREATE TABLE chat_messages (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id BIGINT NOT NULL,
  sequence BIGINT NOT NULL,
  sender_type VARCHAR(16) NOT NULL,
  message_type VARCHAR(16) NOT NULL DEFAULT 'TEXT',
  content TEXT NULL,
  processing_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  error_code VARCHAR(64) NULL,
  analysis_id BIGINT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_chat_messages_sequence UNIQUE (session_id, sequence),
  CONSTRAINT chk_chat_messages_sender CHECK (sender_type IN
    ('CUSTOMER','AI','HUMAN','SYSTEM')),
  CONSTRAINT chk_chat_messages_type CHECK (message_type IN
    ('TEXT','INTENT','STATUS','ERROR')),
  CONSTRAINT chk_chat_messages_processing CHECK (processing_status IN
    ('PENDING','SUCCESS','FAILED'))
);

CREATE INDEX idx_chat_messages_session_created ON chat_messages(session_id, created_at);
