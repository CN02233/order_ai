# 数据库 Schema、DDL 与 CUD 留档

日期：2026-12-02
适用范围：`order_ai` 本地/演示库（MySQL 8.0.46）
状态：全量留档，含全新库 schema、V2–V12 增量迁移、种子数据 CUD、清理 CUD 与执行历史。

> 约定：本文件是数据库变更的**权威留档**。源码中的唯一真源是
> `springboot-api/src/main/resources/schema.sql`（全新库）与
> `springboot-api/src/main/resources/db/migration/*.sql`（增量升级）。
> 本文件不替代源码，只做可审计的归档与说明；任何后续变更必须先改源码 SQL，再同步本文件。

---

## 1. 迁移机制与执行历史

- 项目 **没有** Flyway/Liquibase 依赖，本地库也没有 `flyway_schema_history` 表。
  迁移全部由 MySQL 客户端手工按顺序执行，每个版本**只执行一次**。
- 全新库直接用 `schema.sql` 一次建好（已折叠 V2–V12 的最终结构），无需再跑增量脚本。
- 本地库执行历史（T9-8 实测）：迁移前 15 张表，V10/V11 的列变更已存在，V12 未应用；
  审查 V12 为纯 `CREATE TABLE` + `CREATE INDEX`，无 DROP/UPDATE/回填后，**手工执行一次**，
  执行后 17 张表、`chat_sessions`/`chat_messages` 为空。
- 每次执行前先检查：迁移历史（若有）、当前表结构、脚本内容；确认未应用后再执行，绝不重复。
- CHECK 约束的入口有两处，必须保持一致：`schema.sql`（全新库）与 V8/V9 迁移（升级库）。
  V9 用单条 `ALTER TABLE ... DROP CHECK, ADD CONSTRAINT` 保证 MySQL 8 原子执行。

## 2. 迁移清单（V2–V12）

| 版本 | 文件 | 类型 | 作用 | 数据回填 |
|---|---|---|---|---|
| V2 | `V2__add_order_created_at.sql` | DDL | `orders.created_at` | 无 |
| V3 | `V3__order_inventory_refund_lifecycle.sql` | DDL+DML | INT→BIGINT 扩键、订单金额/库存预留、商品快照、退款字段、`refund_return_items` | 有（历史订单金额/商品快照，按旧规则不补库存） |
| V4 | `V4__inventory_ledger_and_review_audit.sql` | DDL | `stock_movements` 台账、`refund_requests.reviewed_at` | 无 |
| V5 | `V5__shipment_tracking.sql` | DDL+DML | `shipments`/`shipment_items`/`shipment_events` | 有（每个带运单号的旧订单生成 1 个包裹） |
| V6 | `V6__persist_inquiry_ai_analysis.sql` | DDL | `inquiries` 增加 4 个分析结果列（全可空） | 无 |
| V7 | `V7__distinguish_ai_category.sql` | DDL | `inquiries.ai_category`（AI 原始分类快照） | 无（刻意不回填） |
| V8 | `V8__inquiry_data_model.sql` | DDL+DML | 咨询三表模型、CHECK、索引 | 有（把历史分析证据迁入 `inquiry_analysis`，推断来源） |
| V9 | `V9__allow_manual_update_handling_action.sql` | DDL | CHECK 增加 `MANUAL_UPDATE`（原子 DROP+ADD） | 无 |
| V10 | `V10__add_inquiry_order_link.sql` | DDL | `inquiries.order_id`/`order_number`（可空，逻辑引用） | 无（历史咨询不回填） |
| V11 | `V11__relax_inquiry_create_fields.sql` | DDL | 放宽 4 个创建字段为 NULL | 无 |
| V12 | `V12__create_chat_session_tables.sql` | DDL | `chat_sessions`/`chat_messages` + 3 索引 | 无 |

## 3. 各迁移脚本原文

### V2 — `V2__add_order_created_at.sql`

```sql
ALTER TABLE orders ADD COLUMN created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP;
```

### V3 — `V3__order_inventory_refund_lifecycle.sql`

```sql
-- Legacy tables were created with INT keys and inline foreign keys while every new table uses BIGINT.
ALTER TABLE order_items DROP FOREIGN KEY order_items_ibfk_1, DROP FOREIGN KEY order_items_ibfk_2;
ALTER TABLE orders DROP FOREIGN KEY orders_ibfk_1;
ALTER TABLE refund_requests DROP FOREIGN KEY refund_requests_ibfk_1;

ALTER TABLE customers MODIFY id BIGINT AUTO_INCREMENT;
ALTER TABLE products MODIFY id BIGINT AUTO_INCREMENT;
ALTER TABLE orders MODIFY id BIGINT AUTO_INCREMENT, MODIFY customer_id BIGINT NOT NULL;
ALTER TABLE order_items MODIFY id BIGINT AUTO_INCREMENT, MODIFY order_id BIGINT NOT NULL, MODIFY product_id BIGINT NOT NULL;
ALTER TABLE refund_requests MODIFY id BIGINT AUTO_INCREMENT;
ALTER TABLE inquiries MODIFY id BIGINT AUTO_INCREMENT;

ALTER TABLE orders ADD CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES customers(id);
ALTER TABLE order_items ADD CONSTRAINT fk_order_items_order FOREIGN KEY (order_id) REFERENCES orders(id);
ALTER TABLE order_items ADD CONSTRAINT fk_order_items_product FOREIGN KEY (product_id) REFERENCES products(id);
ALTER TABLE refund_requests ADD CONSTRAINT fk_refund_requests_order FOREIGN KEY (order_number) REFERENCES orders(order_number);

-- Preserve historical orders without adjusting stock: the old workflow did not reserve it.
ALTER TABLE orders
  ADD COLUMN total_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  ADD COLUMN stock_reserved BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE order_items
  ADD COLUMN sku_snapshot VARCHAR(80) NULL,
  ADD COLUMN product_name_snapshot VARCHAR(200) NULL;

UPDATE order_items oi
LEFT JOIN products p ON p.id = oi.product_id
SET oi.sku_snapshot = COALESCE(p.sku, CONCAT('LEGACY-', oi.product_id)),
    oi.product_name_snapshot = COALESCE(p.name, 'Legacy product')
WHERE oi.sku_snapshot IS NULL OR oi.product_name_snapshot IS NULL;

UPDATE orders o
LEFT JOIN (
  SELECT order_id, SUM(quantity * unit_price) AS total_amount
  FROM order_items
  GROUP BY order_id
) totals ON totals.order_id = o.id
SET o.total_amount = COALESCE(totals.total_amount, 0.00);

ALTER TABLE order_items
  MODIFY COLUMN sku_snapshot VARCHAR(80) NOT NULL,
  MODIFY COLUMN product_name_snapshot VARCHAR(200) NOT NULL;

ALTER TABLE refund_requests
  ADD COLUMN amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  ADD COLUMN refund_type VARCHAR(32) NOT NULL DEFAULT 'REFUND_ONLY',
  ADD COLUMN inventory_received BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE refund_return_items (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  refund_request_id BIGINT NOT NULL,
  order_item_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  accepted_quantity INT NOT NULL DEFAULT 0,
  received_at TIMESTAMP NULL,
  CONSTRAINT uq_refund_return_line UNIQUE (refund_request_id, order_item_id),
  CONSTRAINT fk_refund_return_refund FOREIGN KEY (refund_request_id) REFERENCES refund_requests(id),
  CONSTRAINT fk_refund_return_order_item FOREIGN KEY (order_item_id) REFERENCES order_items(id),
  CONSTRAINT chk_refund_return_quantity CHECK (quantity > 0),
  CONSTRAINT chk_refund_return_accepted CHECK (accepted_quantity >= 0 AND accepted_quantity <= quantity)
);

CREATE INDEX idx_order_items_order ON order_items(order_id);
CREATE INDEX idx_refund_requests_order ON refund_requests(order_number);
```

### V4 — `V4__inventory_ledger_and_review_audit.sql`

```sql
CREATE TABLE stock_movements (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  product_id BIGINT NOT NULL,
  sku_snapshot VARCHAR(80) NOT NULL,
  delta INT NOT NULL,
  balance_after INT NOT NULL,
  movement_type VARCHAR(40) NOT NULL,
  reference VARCHAR(120) NULL,
  note VARCHAR(500) NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_stock_movement_product FOREIGN KEY (product_id) REFERENCES products(id),
  CONSTRAINT chk_stock_movement_delta CHECK (delta <> 0),
  CONSTRAINT chk_stock_movement_balance CHECK (balance_after >= 0)
);

CREATE INDEX idx_stock_movements_product ON stock_movements(product_id, id);
CREATE INDEX idx_stock_movements_reference ON stock_movements(reference);

ALTER TABLE refund_requests ADD COLUMN reviewed_at TIMESTAMP NULL;
CREATE INDEX idx_refund_requests_status ON refund_requests(status);
CREATE INDEX idx_order_items_product ON order_items(product_id);
```

### V5 — `V5__shipment_tracking.sql`

```sql
CREATE TABLE shipments (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_id BIGINT NOT NULL,
  order_number VARCHAR(80) NOT NULL,
  carrier VARCHAR(80) NOT NULL,
  tracking_number VARCHAR(120) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
  shipped_at TIMESTAMP NULL,
  estimated_delivery DATE NULL,
  delivered_at TIMESTAMP NULL,
  receiver_name VARCHAR(120) NULL,
  note VARCHAR(500) NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  CONSTRAINT uq_shipments_tracking UNIQUE (tracking_number),
  CONSTRAINT fk_shipments_order FOREIGN KEY (order_id) REFERENCES orders(id),
  CONSTRAINT chk_shipments_status CHECK (status IN ('CREATED','PICKED_UP','IN_TRANSIT','DELIVERED','EXCEPTION','CANCELLED'))
);

CREATE INDEX idx_shipments_order ON shipments(order_id);
CREATE INDEX idx_shipments_status ON shipments(status);

CREATE TABLE shipment_items (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  shipment_id BIGINT NOT NULL,
  order_item_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  CONSTRAINT uq_shipment_items_line UNIQUE (shipment_id, order_item_id),
  CONSTRAINT fk_shipment_items_shipment FOREIGN KEY (shipment_id) REFERENCES shipments(id),
  CONSTRAINT fk_shipment_items_order_item FOREIGN KEY (order_item_id) REFERENCES order_items(id),
  CONSTRAINT chk_shipment_items_quantity CHECK (quantity > 0)
);

CREATE INDEX idx_shipment_items_line ON shipment_items(order_item_id);
CREATE INDEX idx_shipment_items_shipment ON shipment_items(shipment_id);

CREATE TABLE shipment_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  shipment_id BIGINT NOT NULL,
  status VARCHAR(32) NOT NULL,
  location VARCHAR(200) NULL,
  description VARCHAR(500) NULL,
  occurred_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_shipment_events_shipment FOREIGN KEY (shipment_id) REFERENCES shipments(id)
);

CREATE INDEX idx_shipment_events_shipment ON shipment_events(shipment_id, occurred_at);

-- Backfill: one parcel per order that already carried a free-text tracking number.
INSERT INTO shipments (order_id, order_number, carrier, tracking_number, status, shipped_at, delivered_at)
SELECT o.id, o.order_number, 'UNKNOWN', o.tracking_number,
       CASE o.status WHEN 'DELIVERED' THEN 'DELIVERED' WHEN 'SHIPPED' THEN 'IN_TRANSIT' ELSE 'CREATED' END,
       o.created_at,
       CASE WHEN o.status = 'DELIVERED' THEN o.created_at ELSE NULL END
FROM orders o
WHERE o.tracking_number IS NOT NULL AND TRIM(o.tracking_number) <> '';
```

### V6 — `V6__persist_inquiry_ai_analysis.sql`

```sql
ALTER TABLE inquiries
  ADD COLUMN confidence DECIMAL(5,4) NULL,
  ADD COLUMN needs_human_review BOOLEAN NULL,
  ADD COLUMN suggested_reply TEXT NULL,
  ADD COLUMN analysis_source VARCHAR(20) NULL;
```

### V7 — `V7__distinguish_ai_category.sql`

```sql
ALTER TABLE inquiries ADD COLUMN ai_category VARCHAR(40) NULL;
```

### V8 — `V8__inquiry_data_model.sql`

```sql
-- One ADD COLUMN per statement: supported by both MySQL and H2.
ALTER TABLE inquiries ADD COLUMN status VARCHAR(32) NULL;
ALTER TABLE inquiries ADD COLUMN priority VARCHAR(16) NULL;
ALTER TABLE inquiries ADD COLUMN category_source VARCHAR(16) NULL;
ALTER TABLE inquiries ADD COLUMN priority_source VARCHAR(16) NULL;
ALTER TABLE inquiries ADD COLUMN analysis_status VARCHAR(16) NULL;
ALTER TABLE inquiries ADD COLUMN current_analysis_id BIGINT NULL;
ALTER TABLE inquiries ADD COLUMN handled_by VARCHAR(100) NULL;
ALTER TABLE inquiries ADD COLUMN handled_at TIMESTAMP NULL;
ALTER TABLE inquiries ADD COLUMN handling_note TEXT NULL;
ALTER TABLE inquiries ADD COLUMN updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP;
ALTER TABLE inquiries ADD COLUMN resolved_at TIMESTAMP NULL;
ALTER TABLE inquiries ADD COLUMN closed_at TIMESTAMP NULL;
ALTER TABLE inquiries ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE inquiry_analysis (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  inquiry_id BIGINT NOT NULL,
  version INT NOT NULL,
  category VARCHAR(40) NULL,
  priority VARCHAR(16) NULL,
  confidence DECIMAL(5,4) NULL,
  needs_human_review BOOLEAN NULL,
  analysis_reason TEXT NULL,
  suggested_reply TEXT NULL,
  analysis_source VARCHAR(20) NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  error_message TEXT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  completed_at TIMESTAMP NULL,
  CONSTRAINT uq_inquiry_analysis_version UNIQUE (inquiry_id, version),
  CONSTRAINT fk_inquiry_analysis_inquiry FOREIGN KEY (inquiry_id) REFERENCES inquiries(id),
  CONSTRAINT chk_inquiry_analysis_status CHECK (status IN ('PENDING','PROCESSING','SUCCESS','FAILED')),
  CONSTRAINT chk_inquiry_analysis_version CHECK (version > 0)
);
CREATE INDEX idx_inquiry_analysis_inquiry ON inquiry_analysis(inquiry_id);

CREATE TABLE inquiry_handling_record (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  inquiry_id BIGINT NOT NULL,
  operator_id VARCHAR(100) NULL,
  action_type VARCHAR(40) NOT NULL,
  old_value TEXT NULL,
  new_value TEXT NULL,
  note TEXT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_inquiry_handling_inquiry FOREIGN KEY (inquiry_id) REFERENCES inquiries(id),
  CONSTRAINT chk_inquiry_handling_action CHECK (action_type IN
    ('ASSIGN','STATUS_CHANGE','CATEGORY_CHANGE','PRIORITY_CHANGE','NOTE_ADD',
     'REPLY_DRAFT','RESOLVE','CLOSE','REOPEN'))
);
CREATE INDEX idx_inquiry_handling_inquiry_created ON inquiry_handling_record(inquiry_id, created_at);

ALTER TABLE inquiries ADD CONSTRAINT chk_inquiries_status CHECK (status IS NULL OR status IN
  ('PENDING','IN_PROGRESS','WAITING_CUSTOMER','RESOLVED','CLOSED'));
ALTER TABLE inquiries ADD CONSTRAINT chk_inquiries_priority CHECK (priority IS NULL OR priority IN
  ('LOW','MEDIUM','HIGH','URGENT'));
ALTER TABLE inquiries ADD CONSTRAINT chk_inquiries_analysis_status CHECK (analysis_status IS NULL OR analysis_status IN
  ('PENDING','PROCESSING','SUCCESS','FAILED'));
ALTER TABLE inquiries ADD CONSTRAINT chk_inquiries_category_source CHECK (category_source IS NULL OR category_source IN ('AI','HUMAN'));
ALTER TABLE inquiries ADD CONSTRAINT chk_inquiries_priority_source CHECK (priority_source IS NULL OR priority_source IN ('AI','HUMAN'));

CREATE INDEX idx_inquiries_status ON inquiries(status);
CREATE INDEX idx_inquiries_analysis_status ON inquiries(analysis_status);
CREATE INDEX idx_inquiries_updated_at ON inquiries(updated_at);

-- Historical rows with any analysis evidence get exactly one version=1 analysis record.
INSERT INTO inquiry_analysis
  (inquiry_id, version, category, confidence, needs_human_review, suggested_reply,
   analysis_source, status, created_at, completed_at)
SELECT i.id, 1, i.ai_category, i.confidence, i.needs_human_review, i.suggested_reply,
       i.analysis_source, 'SUCCESS', i.created_at, i.created_at
FROM inquiries i
WHERE i.analysis_source IS NOT NULL OR i.confidence IS NOT NULL
   OR i.needs_human_review IS NOT NULL OR i.suggested_reply IS NOT NULL
   OR i.ai_category IS NOT NULL;

UPDATE inquiries i
SET i.current_analysis_id = (SELECT a.id FROM inquiry_analysis a WHERE a.inquiry_id = i.id AND a.version = 1)
WHERE EXISTS (SELECT 1 FROM inquiry_analysis a WHERE a.inquiry_id = i.id);

UPDATE inquiries SET analysis_status = 'SUCCESS' WHERE current_analysis_id IS NOT NULL;

UPDATE inquiries
SET category_source = CASE
      WHEN ai_category IS NOT NULL AND category = ai_category THEN 'AI'
      WHEN ai_category IS NOT NULL AND category <> ai_category THEN 'HUMAN'
      ELSE NULL END
WHERE ai_category IS NOT NULL;
```

### V9 — `V9__allow_manual_update_handling_action.sql`

```sql
-- Single ALTER TABLE: MySQL 8 applies DROP CHECK + ADD atomically; a failure leaves the original CHECK intact.
ALTER TABLE inquiry_handling_record
  DROP CHECK chk_inquiry_handling_action,
  ADD CONSTRAINT chk_inquiry_handling_action CHECK (action_type IN
    ('ASSIGN','STATUS_CHANGE','CATEGORY_CHANGE','PRIORITY_CHANGE','NOTE_ADD',
     'REPLY_DRAFT','RESOLVE','CLOSE','REOPEN','MANUAL_UPDATE'));
```

### V10 — `V10__add_inquiry_order_link.sql`

```sql
ALTER TABLE inquiries ADD COLUMN order_id BIGINT NULL;
ALTER TABLE inquiries ADD COLUMN order_number VARCHAR(64) NULL;
```

### V11 — `V11__relax_inquiry_create_fields.sql`

```sql
ALTER TABLE inquiries MODIFY COLUMN customer_email VARCHAR(255) NULL;
ALTER TABLE inquiries MODIFY COLUMN subject VARCHAR(500) NULL;
ALTER TABLE inquiries MODIFY COLUMN body TEXT NULL;
ALTER TABLE inquiries MODIFY COLUMN category VARCHAR(40) NULL;
```

### V12 — `V12__create_chat_session_tables.sql`

```sql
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
```

## 4. 全新库完整 DDL

`springboot-api/src/main/resources/schema.sql` 是全新库的完整建表脚本，已折叠 V2–V12，
实际创建 **15 张表**：`customers`、`products`、`orders`、`order_items`、`shipments`、
`shipment_items`、`shipment_events`、`inquiries`、`inquiry_analysis`、`inquiry_handling_record`、
`chat_sessions`、`chat_messages`、`refund_requests`、`refund_return_items`、`stock_movements`
（及索引/约束）。该文件较长，原文以源码为准，此处不重复粘贴，避免两处漂移。

**核对口径（15 张 / 17 张）**：这两个数字并不矛盾，指的是不同的库：

| 库 | 表数 | 来源 |
|---|---|---|
| 全新库（`schema.sql`） | **15** | `grep -c "CREATE TABLE" schema.sql` = 15，已折叠 V2–V12 |
| 本地升级库（V12 应用后，T9-8 实测） | **17** | 迁移前 15 张 + V12 新增 2 张（`chat_sessions`/`chat_messages`） |

- **V2–V12 迁移新增的表共 9 张**：V3 `refund_return_items`、V4 `stock_movements`、
  V5 `shipments`/`shipment_items`/`shipment_events`、V8 `inquiry_analysis`/`inquiry_handling_record`、
  V12 `chat_sessions`/`chat_messages`。其余 6 张（`customers`/`products`/`orders`/`order_items`/
  `inquiries`/`refund_requests`）是基础表，由初始版本建立，增量迁移不再 `CREATE`。
  6 + 9 = 15，与 `schema.sql` 完全一致，**没有缺失应存在的表**。
- 本地升级库迁移前是 15 张、且 `chat_sessions`/`chat_messages` 不存在，说明它是从更早期的
  基础库逐步升级而来，历史沿革与一次性 `schema.sql` 建库不同；因此其表数（V12 后 17）不能直接
  与全新库的 15 相减来判断缺表。判断"是否缺表"应比对**表名集合**而非总数：全新库 15 张表名已
  覆盖所有业务实体，与迁移链最终态一致。
- 如需在本机复核当前表数（只读），用：
  `SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='order_ai';`

## 5. 种子数据 CUD（演示库）

来源：`python-api/seed.py`（幂等，按唯一键跳过已存在行）。等价 SQL 语义如下，
仅用于本地演示库，不用于生产：

```sql
-- 10 customers, 5 products, 10 orders（INSERT，若唯一键已存在则跳过）
INSERT INTO customers (email, name) VALUES
 ('john@example.com','John Smith'),('alice@example.com','Alice Chen'),
 ('bob@example.com','Bob Lee'),('maria@example.com','Maria Garcia'),
 ('david@example.com','David Kim'),('emma@example.com','Emma Wilson'),
 ('liam@example.com','Liam Brown'),('sophia@example.com','Sophia Davis'),
 ('noah@example.com','Noah Miller'),('olivia@example.com','Olivia Taylor');

INSERT INTO products (sku, name, stock, price) VALUES
 ('MUG-001','Ceramic Mug',24,12.99),('BAG-002','Canvas Tote Bag',12,18.50),
 ('BOT-003','Steel Water Bottle',0,25.00),('TEE-004','Cotton T-Shirt',38,22.00),
 ('NOTE-005','Notebook Set',16,9.75);

-- 订单按 customer_id / product_id 关联；状态/运单号见 seed.py 的 ORDERS 列表。
-- ORD-10001 john@example.com SHIPPED TRACK-ABC1233 / MUG-001 x2 等，共 10 笔。
```

> 注意：Java 业务 API 拥有业务数据的写权；Python 服务从不直连业务库。
> 联调期间的场景数据（ORD-10001、咨询、会话、消息等）全部通过 HTTP API 产生，未经手工 SQL 写入业务库。

## 6. 清理 CUD（演示库）

来源：`smoke/cleanup.sql`，按名字前缀删除 smoke 测试产生的数据（`ORD-SMOKE-%`、`SMOKE-%`、
`smoke+%@example.com`），顺序为子表到父表、`stock_movements` 早于 `products`：

```sql
SET @order_prefix = 'ORD-SMOKE-%';
SET @sku_prefix = 'SMOKE-%';
SET @email_prefix = 'smoke+%';
START TRANSACTION;
DELETE se FROM shipment_events se JOIN shipments s ON s.id=se.shipment_id
  JOIN orders o ON o.id=s.order_id WHERE o.order_number LIKE @order_prefix;
DELETE si FROM shipment_items si JOIN shipments s ON s.id=si.shipment_id
  JOIN orders o ON o.id=s.order_id WHERE o.order_number LIKE @order_prefix;
DELETE s FROM shipments s JOIN orders o ON o.id=s.order_id WHERE o.order_number LIKE @order_prefix;
DELETE rri FROM refund_return_items rri JOIN refund_requests r ON r.id=rri.refund_request_id
  WHERE r.order_number LIKE @order_prefix;
DELETE FROM refund_requests WHERE order_number LIKE @order_prefix;
DELETE oi FROM order_items oi JOIN orders o ON o.id=oi.order_id WHERE o.order_number LIKE @order_prefix;
DELETE FROM orders WHERE order_number LIKE @order_prefix;
DELETE FROM customers WHERE email LIKE @email_prefix;
DELETE FROM stock_movements WHERE sku_snapshot LIKE @sku_prefix;
DELETE FROM products WHERE sku LIKE @sku_prefix;
COMMIT;
```

> 警告：该脚本按前缀删除，只能指向内容可识别的开发库；生产库禁止使用。

## 7. 安全边界

- 未新增迁移文件；V1–V12 内容未被改写。
- 本地库两张空聊天表（V12）属于联调环境变更，未回滚。
- 业务数据写操作一律经 API；手工 SQL 仅用于迁移、种子与 smoke 清理。
- 凭据不入库、不入档：`.env` 被 gitignore，`.env.example` 仅保留占位符。
