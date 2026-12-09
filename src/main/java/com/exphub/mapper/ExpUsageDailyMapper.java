package com.exphub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.exphub.entity.ExpUsageDaily;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 经验使用看板查询（派单 W-20261209-000024）。
 *
 * <p>所有看板查询只读 exp_usage_daily（按天汇总表），不扫明细；
 * 查询窗口统一由 Service 白名单校验后传入 days 参数。
 * 遵守 AGENTS.md 红线 9：注解 SQL 里不使用尖括号。
 */
@Mapper
public interface ExpUsageDailyMapper extends BaseMapper<ExpUsageDaily> {

    /**
     * 经验使用榜：按 doc 聚合窗口内 HIT / READ / FEEDBACK，按「被点开次数」排序。
     * 点开才是真用了 —— 搜出来可能只是扫过标题（单子验收标准 3）。
     */
    @Select("SELECT u.doc_id AS docId, d.title AS title, d.category AS category, " +
            "SUM(u.hit_count) AS hits, SUM(u.read_count) AS reads, " +
            "SUM(u.feedback_useful) AS useful, SUM(u.feedback_total) AS feedbackTotal " +
            "FROM exp_usage_daily u LEFT JOIN docs d ON d.id = u.doc_id " +
            "WHERE u.stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "GROUP BY u.doc_id, d.title, d.category " +
            "ORDER BY reads DESC, hits DESC, useful DESC " +
            "LIMIT #{limit}")
    List<Map<String, Object>> usageRanking(@Param("days") int days, @Param("limit") int limit);

    /** 窗口内汇总：总 HIT / 总 READ / 总反馈 / 有 READ 的经验数。 */
    @Select("SELECT COALESCE(SUM(hit_count),0) AS totalHits, " +
            "COALESCE(SUM(read_count),0) AS totalReads, " +
            "COALESCE(SUM(feedback_useful),0) AS totalUseful, " +
            "COALESCE(SUM(feedback_total),0) AS totalFeedback, " +
            "COUNT(DISTINCT CASE WHEN read_count > 0 THEN doc_id END) AS readDocs " +
            "FROM exp_usage_daily " +
            "WHERE stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY)")
    Map<String, Object> overview(@Param("days") int days);

    /**
     * 零使用清单之一：被搜出过（HIT>0）但从没人点开（READ=0）。
     * 两种信号都在同一张按天表里，用 HAVING 区分。
     */
    @Select("SELECT u.doc_id AS docId, d.title AS title, SUM(u.hit_count) AS hits " +
            "FROM exp_usage_daily u LEFT JOIN docs d ON d.id = u.doc_id " +
            "WHERE u.stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "GROUP BY u.doc_id, d.title " +
            "HAVING SUM(u.hit_count) > 0 AND SUM(u.read_count) = 0 " +
            "ORDER BY hits DESC LIMIT #{limit}")
    List<Map<String, Object>> hitButNoRead(@Param("days") int days, @Param("limit") int limit);

    /**
     * 零使用清单之二：窗口内有 READ 但从没被 HIT 过（AI 直读，搜索没召回）。
     * 用 LEFT JOIN 自身同条件聚合，避免嵌套 SELECT 在 MySQL 5.7 的物化低效。
     */
    @Select("SELECT t.doc_id AS docId, d.title AS title, SUM(t.read_count) AS reads " +
            "FROM exp_usage_daily t LEFT JOIN docs d ON d.id = t.doc_id " +
            "WHERE t.stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "  AND t.read_count > 0 " +
            "  AND NOT EXISTS (SELECT 1 FROM exp_usage_daily h " +
            "     WHERE h.doc_id = t.doc_id AND h.hit_count > 0 " +
            "       AND h.stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY)) " +
            "GROUP BY t.doc_id, d.title " +
            "ORDER BY reads DESC LIMIT #{limit}")
    List<Map<String, Object>> readButNoHit(@Param("days") int days, @Param("limit") int limit);

    /** 每日趋势（HIT / READ 两条线）。 */
    @Select("SELECT stat_date AS statDate, SUM(hit_count) AS hits, SUM(read_count) AS reads " +
            "FROM exp_usage_daily " +
            "WHERE stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "GROUP BY stat_date ORDER BY stat_date")
    List<Map<String, Object>> dailyTrend(@Param("days") int days);

    /** 窗口内被搜出过（HIT>0）的 doc 数，用于算「从未被搜出」。 */
    @Select("SELECT COUNT(DISTINCT doc_id) FROM exp_usage_daily " +
            "WHERE stat_date >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) AND hit_count > 0")
    Long hitDocCount(@Param("days") int days);
}
