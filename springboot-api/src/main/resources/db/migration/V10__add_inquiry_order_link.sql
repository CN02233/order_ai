-- V10: optional order link on inquiries (T8-1).
-- EN: order_id is a logical reference to orders.id (no physical FK, so inquiry and order
--     lifecycles stay independent). order_number is a denormalized display copy so list/detail
--     responses can show the order number without a join. Both columns are NULL: historical
--     inquiries are NEVER backfilled, and inquiries submitted without an order stay unlinked.
-- 中文：order_id 是指向 orders.id 的逻辑引用（不建物理外键，使咨询与订单生命周期互不牵制）。
--     order_number 是反范式的展示副本，便于列表/详情无需 join 即显示订单编号。两列均为 NULL：
--     历史咨询绝不回填，未选择订单提交的咨询保持未关联。

ALTER TABLE inquiries ADD COLUMN order_id BIGINT NULL;
ALTER TABLE inquiries ADD COLUMN order_number VARCHAR(64) NULL;
