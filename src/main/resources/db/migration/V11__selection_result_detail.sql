-- 拒绝原因的结构化明细（JSON 文本），回答「我为什么没选上」
ALTER TABLE selection_requests ADD COLUMN result_detail TEXT NULL;
