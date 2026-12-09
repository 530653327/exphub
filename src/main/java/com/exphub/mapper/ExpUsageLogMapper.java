package com.exphub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.exphub.entity.ExpUsageLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 经验使用明细写入通道（派单 W-20261209-000024）。
 *
 * <p>业务写入只用 BaseMapper.insert（原子追加）；rollup 把明细聚合成按天汇总表。
 * 本 Mapper 不含任何 update/delete 明细行的语句 —— 明细只追加是本表硬约束。
 */
@Mapper
public interface ExpUsageLogMapper extends BaseMapper<ExpUsageLog> {

    /**
     * 从明细重算最近 120 天（覆盖 90 天保留窗口 + 余量）的按天汇总，幂等 upsert。
     *
     * <p>为什么每次看板打开都全量重算这一区间：埋点写入与聚合之间存在时间差，
     * 若只rollup「最近 1 天」，连续几天没人看板就会漏掉前面几天的聚合。
     * 120 天明细约 15 万行，GROUP BY 聚合数百毫秒，看板打开时跑一次可接受。
     * ON DUPLICATE KEY UPDATE 保证重跑不重复计数（唯一键 = stat_date + doc_id）。
     *
     * <p>注意：不用 MySQL 8 的窗口函数（生产是 5.7.44）；CASE WHEN 里不使用尖括号，
     * 遵守 AGENTS.md 红线 9（@Select/注解 SQL 里 `<` `>` 需转义）。
     */
    @Update("INSERT INTO exp_usage_daily " +
            "(stat_date, doc_id, hit_count, read_count, feedback_useful, feedback_total, created_at, updated_at) " +
            "SELECT DATE(created_at), doc_id, " +
            "  SUM(CASE WHEN event_type = 'HIT' THEN 1 ELSE 0 END), " +
            "  SUM(CASE WHEN event_type = 'READ' THEN 1 ELSE 0 END), " +
            "  SUM(CASE WHEN event_type = 'FEEDBACK' AND helpful = 1 THEN 1 ELSE 0 END), " +
            "  SUM(CASE WHEN event_type = 'FEEDBACK' THEN 1 ELSE 0 END), " +
            "  NOW(), NOW() " +
            "FROM exp_usage_log " +
            "WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL 120 DAY) " +
            "GROUP BY DATE(created_at), doc_id " +
            "ON DUPLICATE KEY UPDATE " +
            "  hit_count = VALUES(hit_count), " +
            "  read_count = VALUES(read_count), " +
            "  feedback_useful = VALUES(feedback_useful), " +
            "  feedback_total = VALUES(feedback_total), " +
            "  updated_at = NOW()")
    int rollupDaily();

    /** 明细总数（看板自证「从上线起算，未回填存量」）。 */
    @org.apache.ibatis.annotations.Select("SELECT COUNT(*) FROM exp_usage_log")
    long countAll();

    /** 最早一条明细时间（看板展示埋点生效起点）。 */
    @org.apache.ibatis.annotations.Select("SELECT MIN(created_at) FROM exp_usage_log")
    java.time.LocalDateTime earliestAt();
}
