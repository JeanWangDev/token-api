-- 渠道出口代理：本地联调时 OpenAI 走代理、国产模型直连，代理必须是「每渠道」属性
ALTER TABLE channels ADD COLUMN proxy_url VARCHAR(255) NULL AFTER path;
