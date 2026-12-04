-- ============================================================================
-- 支付通道（聚合支付 / USDT / mock）：
--   1) orders 补齐渠道与支付单字段，支撑「下单即出码 → 轮询/回调 → 上账」
--   2) pay_notify_logs 记录每一次回调原文，用于排障与申诉举证
-- ============================================================================

ALTER TABLE orders ADD COLUMN channel VARCHAR(20);
ALTER TABLE orders ADD COLUMN pay_url VARCHAR(512);
ALTER TABLE orders ADD COLUMN qr_content VARCHAR(512);
ALTER TABLE orders ADD COLUMN expired_at TIMESTAMP;
ALTER TABLE orders ADD COLUMN notify_raw TEXT;
ALTER TABLE orders ADD COLUMN closed_at TIMESTAMP;
ALTER TABLE orders ADD COLUMN refund_status VARCHAR(20);
ALTER TABLE orders ADD COLUMN refund_amount DECIMAL(12,2);
ALTER TABLE orders ADD COLUMN refund_reason VARCHAR(200);
ALTER TABLE orders ADD COLUMN refund_at TIMESTAMP;
ALTER TABLE orders ADD COLUMN updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP;

CREATE INDEX idx_order_status ON orders (status, created_at);
CREATE INDEX idx_order_channel ON orders (channel, created_at);

CREATE TABLE pay_notify_logs (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  channel    VARCHAR(20),
  order_no   VARCHAR(40),
  trade_no   VARCHAR(64),
  sign_ok    BOOLEAN NOT NULL DEFAULT FALSE,
  handled    BOOLEAN NOT NULL DEFAULT FALSE,
  body       TEXT,
  client_ip  VARCHAR(64),
  message    VARCHAR(255),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_notify_order ON pay_notify_logs (order_no, created_at);
