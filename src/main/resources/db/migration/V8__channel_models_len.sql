-- 按 key 同步模型清单后 models 会变长（OpenAI 一次就是几十个对话模型）
ALTER TABLE channels MODIFY COLUMN models VARCHAR(2000) NULL;
