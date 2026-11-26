-- ============================================================================
-- 派单自动审核开关（2026-11-26 派单 W-20261126-000003）
--
-- 需求：越哥在后台派单列表打开「自动审核」后，新建的待审核单子自动进「待接单」，
--       无需人工再点一次通过；关闭时维持原流程（建单落 REVIEWING，人工审核）。
--
-- 存储口径：全局开关放 key-value 表，不塞进 dispatch_header（那是单据属性，
--          开关是系统级配置，混进去会让每张单都多一列无意义字段）。
--          默认 0（关闭）—— 不因上线改变任何既有审核流程，越哥显式打开才生效。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + INSERT ... WHERE NOT EXISTS，重复跑不报错、不覆盖已改的值。
-- MySQL 5.7.44 不支持 LOCK=NONE / ALGORITHM=INPLACE；DDL 由 deploy.sh 在低峰自动执行。
-- ============================================================================

CREATE TABLE IF NOT EXISTS dispatch_setting (
  setting_key   VARCHAR(64)  NOT NULL COMMENT '配置项键',
  setting_value VARCHAR(255) NOT NULL COMMENT '配置项值（auto_approve: 1=开 0=关）',
  updated_at    DATETIME     NOT NULL COMMENT '最后修改时间',
  PRIMARY KEY (setting_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='派单系统全局设置';

-- 只插入缺失的键，不覆盖越哥已经改过的值
INSERT INTO dispatch_setting(setting_key, setting_value, updated_at)
SELECT 'auto_approve', '0', NOW()
WHERE NOT EXISTS (SELECT 1 FROM dispatch_setting WHERE setting_key = 'auto_approve');

-- 回读自证：部署后这里应返回一行 auto_approve=0（除非越哥已手动改过）
SELECT setting_key, setting_value, updated_at FROM dispatch_setting WHERE setting_key = 'auto_approve';
