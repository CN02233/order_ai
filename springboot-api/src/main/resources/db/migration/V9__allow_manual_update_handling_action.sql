-- V9: allow MANUAL_UPDATE in inquiry_handling_record.action_type.
-- EN: T6-4's human handling path writes MANUAL_UPDATE, which V8's CHECK constraint did not list.
--     MySQL cannot alter a CHECK in place: drop the named constraint and re-add the SAME name with
--     the original nine values plus MANUAL_UPDATE. No row is changed and the CHECK is kept.
--     DROP CHECK is the MySQL syntax available from 8.0.16 (when CHECK started being enforced).
--     The drop and add are combined into ONE ALTER TABLE so MySQL 8 applies them atomically:
--     if the statement fails, the original CHECK is not left dropped (verified in T6-8 fault
--     injection). Apply once, after V8, on existing databases. New databases use schema.sql.
-- 中文：T6-4 人工处理写入 MANUAL_UPDATE，但 V8 的 CHECK 约束未包含该值。MySQL 不支持原地修改 CHECK：删除同名约束后，
--     用原有 9 个值加 MANUAL_UPDATE 以同名重建。不修改任何历史行，CHECK 约束依旧保留。DROP CHECK 是 MySQL 8.0.16+
--     （CHECK 开始真正生效的版本）支持的写法。删除与新增合并为同一条 ALTER TABLE，由 MySQL 8 原子执行：
--     语句失败时不会留下"CHECK 已被删除"的中间状态（T6-8 故障注入已实测）。已有库在 V8 之后执行一次；全新库使用 schema.sql。

ALTER TABLE inquiry_handling_record
  DROP CHECK chk_inquiry_handling_action,
  ADD CONSTRAINT chk_inquiry_handling_action CHECK (action_type IN
    ('ASSIGN','STATUS_CHANGE','CATEGORY_CHANGE','PRIORITY_CHANGE','NOTE_ADD',
     'REPLY_DRAFT','RESOLVE','CLOSE','REOPEN','MANUAL_UPDATE'));
