-- ============================================================
-- W-20261209-000030 第一批 B5：调用日志归档表 + 执行日志表
-- 执行窗口必须先报越哥确认；本脚本只建表/索引、不改 call_logs 现有行。
-- MySQL 5.7.44。幂等：全部 IF NOT EXISTS / information_schema 判定。
-- ============================================================

CREATE TABLE IF NOT EXISTS `call_logs_archive` LIKE `call_logs`;

SET @col_exists = (SELECT COUNT(*) FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE()
                     AND TABLE_NAME = 'call_logs_archive'
                     AND COLUMN_NAME = 'archived_month');
SET @sql = IF(@col_exists = 0,
    'ALTER TABLE `call_logs_archive` ADD COLUMN `archived_month` CHAR(7) NULL COMMENT ''归档月份 yyyy-MM'' AFTER `created_at`',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @idx_exists = (SELECT COUNT(*) FROM information_schema.STATISTICS
                   WHERE TABLE_SCHEMA = DATABASE()
                     AND TABLE_NAME = 'call_logs_archive'
                     AND INDEX_NAME = 'idx_archive_month');
SET @sql = IF(@idx_exists = 0,
    'ALTER TABLE `call_logs_archive` ADD INDEX `idx_archive_month` (`archived_month`, `created_at`)',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS `call_log_archive_run` (
    `id`            BIGINT PRIMARY KEY AUTO_INCREMENT,
    `archive_month` CHAR(7) NOT NULL COMMENT '本次处理的归档月份 yyyy-MM',
    `candidate_rows` INT NOT NULL DEFAULT 0 COMMENT '本轮待归档行数',
    `inserted_rows`  INT NOT NULL DEFAULT 0 COMMENT '实际插入归档表行数',
    `deleted_rows`   INT NOT NULL DEFAULT 0 COMMENT '实际从主表删除行数',
    `cost_ms`        INT NOT NULL DEFAULT 0 COMMENT '耗时毫秒',
    `status`         VARCHAR(16) NOT NULL COMMENT 'SUCCESS / FAIL / MISMATCH',
    `error_msg`      VARCHAR(500) DEFAULT NULL COMMENT '失败原因（截断到列宽）',
    `created_at`     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='调用日志归档执行日志（每次运行一行）';

-- 回滚（仅在回退本次改造时使用，会保留归档副本）：
-- DROP TABLE IF EXISTS `call_log_archive_run`;
-- DROP TABLE IF EXISTS `call_logs_archive`;
