-- V11: align upgraded databases with the create-before-analysis contract.
-- EN: New inquiries are persisted with all AI fields NULL and are filled after the Python call.
--     Fresh databases already declare these columns nullable in schema.sql; upgraded databases
--     kept the old NOT NULL constraints and rejected the initial insert (MySQL 1048). This
--     migration relaxes only nullability. It does not rewrite any existing value.
-- 中文：新咨询先落库，AI 字段保持 NULL，待 Python 分析返回后再回填。全新库在 schema.sql 中已把这些列声明为可空；
--     升级库仍保留旧的 NOT NULL 约束，会拒绝首次插入（MySQL 1048）。本迁移只放宽非空约束，不改写任何历史值。

ALTER TABLE inquiries MODIFY COLUMN customer_email VARCHAR(255) NULL;
ALTER TABLE inquiries MODIFY COLUMN subject VARCHAR(500) NULL;
ALTER TABLE inquiries MODIFY COLUMN body TEXT NULL;
ALTER TABLE inquiries MODIFY COLUMN category VARCHAR(40) NULL;
