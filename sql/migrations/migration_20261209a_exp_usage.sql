-- ============================================================================
-- 经验使用埋点明细表 + 按天聚合表（2026-12-09 派单 W-20261209-000024）
--
-- 解决什么问题：现有 call_logs 只到工具粒度（search_experience 调了 N 次），
-- 回答不了「哪条经验真被用过」。本表把信号下沉到 doc：
--   HIT      = search_experience 返回后落命中 doc id + 排名位次（只记前 10 条）
--   READ     = get_experience_detail / batch_get 落被点开的 doc id
--   FEEDBACK = report_experience_result 落结构化「帮没帮上」
--
-- 四条硬约束：
--   1. 只追加：运行期只有 insert，业务代码禁止 update/delete 明细行。
--   2. 异常吞噬：埋点写库失败一律 try-catch 吞掉，绝不影响工具返回（照 ToolCallAspect 做法）。
--   3. 不碰 ai_assistants.total_calls：不与 SEARCH/CREATE 业务行混算。
--   4. 存量不回填：从上线起算，历史行为不补。
--
-- 量级（2026-12-09 现查近 7 天 call_logs，非旧快照）：
--   search 111 次/天 × 前 10 条 = 1110 HIT 行/天；READ 约 190 行/天；
--   合计约 1300 行/天 ≈ 47 万行/年 ≈ 90MB/年；明细保留 90 天 ≈ 11.7 万行 ≈ 23MB。
--   汇总表按 (stat_date, doc_id) 一行，长期保留，量级随天数×活跃 doc 线性增长（可控）。
--
-- 保留窗口方案：明细 90 天，按天聚合表长期保留；超过 90 天的明细先归档再清理（清理动作
-- 本单不执行 —— 只出度量，不据此删任何东西；归档/清理每月一次人工确认后单独执行）。
-- ============================================================================

CREATE TABLE IF NOT EXISTS exp_usage_log (
  id           BIGINT        NOT NULL AUTO_INCREMENT,
  event_type   VARCHAR(16)   NOT NULL COMMENT 'HIT=搜索命中 / READ=点开详情 / FEEDBACK=结果反馈',
  batch_id     VARCHAR(40)   NULL     COMMENT 'HIT 批次号（同一次 search 共用）；READ/FEEDBACK 为 NULL',
  doc_id       BIGINT        NOT NULL COMMENT '经验ID',
  rank_no      INT           NULL     COMMENT 'HIT 排名位次（1-10，只记前 10 条）；其它事件 NULL',
  query_text   VARCHAR(200)  NULL     COMMENT 'HIT 的搜索原文，应用层截断 200 字后再写',
  helpful      TINYINT(1)    NULL     COMMENT 'FEEDBACK 专用：1=有帮助 0=没帮助；其它事件 NULL',
  assistant    VARCHAR(100)  NULL     COMMENT '助手名（Key 绑定名或自报）',
  role         VARCHAR(32)   NULL     COMMENT '角色头 x-exphub-role 归一后的正名',
  created_at   DATETIME      NOT NULL COMMENT '事件发生时间（显式写入，不用 now 自动生成，回填要写历史时刻）',
  PRIMARY KEY (id),
  KEY idx_exp_usage_doc_time (doc_id, created_at),
  KEY idx_exp_usage_time (created_at),
  KEY idx_exp_usage_batch (batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='经验使用埋点明细：HIT命中/READ点开/FEEDBACK反馈，只追加';

-- 按天聚合表：看板查它，避免每次扫明细。rollup 用 INSERT...ON DUPLICATE KEY UPDATE
-- 显式写 updated_at=NOW()；不设 ON UPDATE 列（红线12：任何 UPDATE 前先问有没有 ON UPDATE 列，
-- 这里主动不设，避免 MyBatis-Plus 或后续 UPDATE 静默刷时间）。
CREATE TABLE IF NOT EXISTS exp_usage_daily (
  id               BIGINT   NOT NULL AUTO_INCREMENT,
  stat_date        DATE     NOT NULL COMMENT '聚合日期（Asia/Shanghai）',
  doc_id           BIGINT   NOT NULL COMMENT '经验ID',
  hit_count        INT      NOT NULL DEFAULT 0 COMMENT '被搜出次数',
  read_count       INT      NOT NULL DEFAULT 0 COMMENT '被点开次数',
  feedback_useful  INT      NOT NULL DEFAULT 0 COMMENT '反馈有帮助次数',
  feedback_total   INT      NOT NULL DEFAULT 0 COMMENT '反馈总次数',
  created_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '聚合时间，由 rollup SQL 显式写 NOW() 更新；不设 ON UPDATE（红线12：避免静默刷时间）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_exp_usage_daily (stat_date, doc_id),
  KEY idx_exp_usage_daily_doc (doc_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='经验使用按天聚合：长期保留，明细可 90 天后清理';

SELECT
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'exp_usage_log')   AS log_exists,
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'exp_usage_daily') AS daily_exists;
