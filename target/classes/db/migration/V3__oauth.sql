-- ============================================================================
-- V3：第三方登录（Google OAuth）
-- users 增加 oauth 绑定字段；密码可为空（纯 OAuth 用户）
-- ============================================================================

ALTER TABLE users ADD COLUMN oauth_provider VARCHAR(20);
ALTER TABLE users ADD COLUMN oauth_subject  VARCHAR(128);
ALTER TABLE users ADD COLUMN avatar_url     VARCHAR(512);
ALTER TABLE users ADD COLUMN last_login_at  TIMESTAMP;

CREATE INDEX idx_users_oauth ON users (oauth_provider, oauth_subject);
