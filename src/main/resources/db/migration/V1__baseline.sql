-- ============================================================================
-- token-api 基线库结构（H2 / MySQL 双兼容）
-- 约定：金额统一用 DECIMAL(18,6)，单位美元额度；人民币价格单独字段
-- ============================================================================

CREATE TABLE users (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  email         VARCHAR(190) NOT NULL,
  password_hash VARCHAR(100) NOT NULL,
  nickname      VARCHAR(60),
  role          VARCHAR(20)  NOT NULL DEFAULT 'user',
  status        VARCHAR(20)  NOT NULL DEFAULT 'active',
  balance       DECIMAL(18,6) NOT NULL DEFAULT 0,
  concurrency   INT NOT NULL DEFAULT 10,
  referral_code VARCHAR(20),
  invited_by    BIGINT,
  created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_users_email ON users (email);
CREATE UNIQUE INDEX uk_users_ref ON users (referral_code);

CREATE TABLE model_groups (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  name        VARCHAR(60) NOT NULL,
  ratio       DECIMAL(8,4) NOT NULL DEFAULT 1,
  description VARCHAR(255),
  concurrency INT NOT NULL DEFAULT 10,
  status      VARCHAR(20) NOT NULL DEFAULT 'active'
);

CREATE TABLE model_catalog (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  name          VARCHAR(80) NOT NULL,
  vendor        VARCHAR(40) NOT NULL,
  group_id      BIGINT NOT NULL,
  input_price   DECIMAL(12,6) NOT NULL DEFAULT 0,
  output_price  DECIMAL(12,6) NOT NULL DEFAULT 0,
  cache_price   DECIMAL(12,6) NOT NULL DEFAULT 0,
  context_limit INT NOT NULL DEFAULT 0,
  endpoints     VARCHAR(120) NOT NULL DEFAULT 'openai',
  description   VARCHAR(255),
  enabled       TINYINT NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX uk_model_name ON model_catalog (name);

CREATE TABLE channels (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  name           VARCHAR(60) NOT NULL,
  type           VARCHAR(24) NOT NULL,
  base_url       VARCHAR(255),
  region         VARCHAR(40),
  credential_enc VARCHAR(1024),
  models         VARCHAR(1024),
  weight         INT NOT NULL DEFAULT 100,
  priority       INT NOT NULL DEFAULT 1,
  status         VARCHAR(20) NOT NULL DEFAULT 'active',
  health_score   DECIMAL(5,2) NOT NULL DEFAULT 100,
  created_at     TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE api_tokens (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id      BIGINT NOT NULL,
  name         VARCHAR(60) NOT NULL,
  key_hash     VARCHAR(64) NOT NULL,
  key_prefix   VARCHAR(16) NOT NULL,
  group_id     BIGINT NOT NULL,
  quota_limit  DECIMAL(18,6) NOT NULL DEFAULT 0,
  quota_used   DECIMAL(18,6) NOT NULL DEFAULT 0,
  concurrency  INT NOT NULL DEFAULT 10,
  ip_whitelist VARCHAR(255),
  expires_at   TIMESTAMP,
  status       VARCHAR(16) NOT NULL DEFAULT 'active',
  created_at   TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_token_hash ON api_tokens (key_hash);
CREATE INDEX idx_token_user ON api_tokens (user_id);

CREATE TABLE ledger (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id       BIGINT NOT NULL,
  type          VARCHAR(24) NOT NULL,
  amount        DECIMAL(18,6) NOT NULL,
  balance_after DECIMAL(18,6) NOT NULL,
  ref_id        VARCHAR(64),
  note          VARCHAR(255),
  created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_ledger_user_time ON ledger (user_id, created_at);

CREATE TABLE request_logs (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_id    VARCHAR(64) NOT NULL,
  user_id       BIGINT NOT NULL,
  token_id      BIGINT,
  model         VARCHAR(80),
  channel_id    BIGINT,
  endpoint      VARCHAR(40),
  input_tokens  INT NOT NULL DEFAULT 0,
  output_tokens INT NOT NULL DEFAULT 0,
  cached_tokens INT NOT NULL DEFAULT 0,
  cost          DECIMAL(18,6) NOT NULL DEFAULT 0,
  standard_cost DECIMAL(18,6) NOT NULL DEFAULT 0,
  latency_ms    INT NOT NULL DEFAULT 0,
  ttfb_ms       INT NOT NULL DEFAULT 0,
  status        VARCHAR(16) NOT NULL DEFAULT 'success',
  error_code    VARCHAR(40),
  ip            VARCHAR(64),
  estimated     TINYINT NOT NULL DEFAULT 0,
  created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_log_request ON request_logs (request_id);
CREATE INDEX idx_log_user_time ON request_logs (user_id, created_at);
CREATE INDEX idx_log_model_time ON request_logs (model, created_at);

CREATE TABLE recharge_packages (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  name       VARCHAR(80) NOT NULL,
  price_cny  DECIMAL(12,2) NOT NULL,
  credit_usd DECIMAL(12,2) NOT NULL,
  tag        VARCHAR(20),
  enabled    TINYINT NOT NULL DEFAULT 1,
  sort_no    INT NOT NULL DEFAULT 0
);

CREATE TABLE orders (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_no   VARCHAR(40) NOT NULL,
  user_id    BIGINT NOT NULL,
  package_id BIGINT NOT NULL,
  amount_cny DECIMAL(12,2) NOT NULL,
  credit_usd DECIMAL(12,2) NOT NULL,
  pay_method VARCHAR(20) NOT NULL DEFAULT 'usdt',
  status     VARCHAR(16) NOT NULL DEFAULT 'pending',
  trade_no   VARCHAR(64),
  paid_at    TIMESTAMP,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_order_no ON orders (order_no);
CREATE UNIQUE INDEX uk_order_trade ON orders (trade_no);
CREATE INDEX idx_order_user ON orders (user_id, created_at);

CREATE TABLE redeem_codes (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  code        VARCHAR(40) NOT NULL,
  credit_usd  DECIMAL(12,2) NOT NULL DEFAULT 0,
  concurrency INT NOT NULL DEFAULT 0,
  status      VARCHAR(16) NOT NULL DEFAULT 'unused',
  used_by     BIGINT,
  used_at     TIMESTAMP,
  expires_at  TIMESTAMP,
  created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_redeem_code ON redeem_codes (code);
