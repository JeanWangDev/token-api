-- 计价透明化（方案 A）：把分组倍率「烘焙」进模型单价，倍率统一归 1。
-- 背景：此前 model_catalog 存厂商原始价，实际扣费 = 原始价 × 分组倍率（国产模型 1.45），
-- 导致客户按页面标价算账，每笔都被多扣 45%。改后「页面看到的价 = 实际扣的价」。
-- 注意：本脚本只执行一次（Flyway versioned），重复执行会二次乘倍率。

-- 1) 国产模型（group 3，唯一已接通上游的分组）：单价 ×1.45 后落库
UPDATE model_catalog
   SET input_price  = ROUND(input_price  * 1.45, 6),
       output_price = ROUND(output_price * 1.45, 6),
       cache_price  = ROUND(cache_price  * 1.45, 6)
 WHERE group_id = 3;

-- 2) 倍率归 1：扣费不再二次放大
UPDATE model_groups SET ratio = 1.0000 WHERE id = 3;

-- 3) 历史账单不做回溯，仅从本次部署起口径一致
