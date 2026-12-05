-- 上游凭证入库：api_key 只存密文（AES-256-GCM），主密钥放环境变量 TOKEN_SECRET_KEY，
-- 不做「密文与密钥同库」这种自欺欺人的加密。
-- 同时补 path：同一渠道可能挂 /chat/completions 或 /compatible-mode/v1/chat/completions。

ALTER TABLE channels ADD COLUMN api_key_enc VARCHAR(4096) NULL;
ALTER TABLE channels ADD COLUMN path VARCHAR(160) NULL;
ALTER TABLE channels ADD COLUMN key_updated_at TIMESTAMP NULL;
ALTER TABLE channels ADD COLUMN last_error VARCHAR(255) NULL;
ALTER TABLE channels ADD COLUMN last_probe_ms INT NULL;

CREATE INDEX idx_channels_priority ON channels (status, priority, id);
