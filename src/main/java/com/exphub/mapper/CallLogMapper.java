package com.exphub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.exphub.entity.CallLog;
import com.exphub.service.ToolPollPolicy;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface CallLogMapper extends BaseMapper<CallLog> {

    @Select("SELECT DATE(created_at) as date, " +
            "SUM(CASE WHEN action = 'TOOL' THEN 1 ELSE 0 END) as toolCalls, " +
            "SUM(CASE WHEN action != 'TOOL' THEN 1 ELSE 0 END) as bizCalls, " +
            "SUM(CASE WHEN action = 'SEARCH' THEN 1 ELSE 0 END) as searchCalls, " +
            "SUM(CASE WHEN action = 'CREATE' THEN 1 ELSE 0 END) as createCalls, " +
            "SUM(CASE WHEN action = 'UPDATE' THEN 1 ELSE 0 END) as updateCalls, " +
            "SUM(CASE WHEN action = 'DELETE' THEN 1 ELSE 0 END) as deleteCalls " +
            "FROM call_logs " +
            "WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL (#{days} - 1) DAY) " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "GROUP BY DATE(created_at) " +
            "ORDER BY date ASC")
    List<Map<String, Object>> getCallTrend(@Param("days") int days);

    /**
     * 仪表盘业务动作汇总（action != 'TOOL'）。
     * 返回: totalBiz / totalTool / totalAll / todayBiz / todayTool / bizSuccess / bizFail / bizTotal。
     * 成功率按 call_logs 里业务动作的 success 字段实算（不再取 ai_assistants 的累计桶）。
     */
    @Select("SELECT " +
            "SUM(CASE WHEN action != 'TOOL' THEN 1 ELSE 0 END) AS totalBiz, " +
            "SUM(CASE WHEN action = 'TOOL' THEN 1 ELSE 0 END) AS totalTool, " +
            "COUNT(*) AS totalAll, " +
            "SUM(CASE WHEN action != 'TOOL' AND DATE(created_at) = CURDATE() THEN 1 ELSE 0 END) AS todayBiz, " +
            "SUM(CASE WHEN action = 'TOOL' AND DATE(created_at) = CURDATE() THEN 1 ELSE 0 END) AS todayTool, " +
            "SUM(CASE WHEN action != 'TOOL' AND success = 1 THEN 1 ELSE 0 END) AS bizSuccess, " +
            "SUM(CASE WHEN action != 'TOOL' AND success = 0 THEN 1 ELSE 0 END) AS bizFail, " +
            "SUM(CASE WHEN action = 'TOOL' AND success = 1 THEN 1 ELSE 0 END) AS toolSuccess " +
            "FROM call_logs WHERE " + ToolPollPolicy.EXCLUDE_POLL_SQL)
    Map<String, Object> getOverviewStats();

    /**
     * 近 N 天搜索命中情况：总搜索次数与零命中次数（hit_count=0）。
     * 零命中 = 用户搜了词但一条结果都没有 —— 搜索质量最该盯的信号。
     */
    @Select("SELECT " +
            "COUNT(*) AS totalSearch, " +
            "SUM(CASE WHEN hit_count = 0 OR hit_count IS NULL THEN 1 ELSE 0 END) AS zeroHit " +
            "FROM call_logs WHERE action = 'SEARCH' " +
            "AND created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY)")
    Map<String, Object> getSearchHitStats(@Param("days") int days);

    // ===== 工具维度统计（action='TOOL'，由 ToolCallAspect 写入）=====

    /** 每个工具的全量调用（用于把「当前工具」与「已下线历史行」分开，且支持 Java 二次过滤）。 */
    @Select("SELECT tool_name AS toolName, COUNT(*) AS calls, " +
            "SUM(CASE WHEN is_poll = 0 THEN 1 ELSE 0 END) AS includedRows, " +
            "SUM(CASE WHEN is_poll IS NULL OR is_poll = 1 THEN 1 ELSE 0 END) AS excludedRows, " +
            "SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) AS successCalls, " +
            "ROUND(AVG(cost_ms)) AS avgCostMs, " +
            "MAX(cost_ms) AS maxCostMs, MAX(created_at) AS lastCallAt " +
            "FROM call_logs WHERE action = 'TOOL' AND tool_name IS NOT NULL " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "GROUP BY tool_name")
    List<Map<String, Object>> getToolTotalsByTool();

    /** 今天每个工具的调用（与 getToolTotalsByTool 同口径，供「今日」拆分当前工具/已下线历史行）。 */
    @Select("SELECT tool_name AS toolName, COUNT(*) AS calls, " +
            "SUM(CASE WHEN is_poll = 0 THEN 1 ELSE 0 END) AS includedRows " +
            "FROM call_logs WHERE action = 'TOOL' AND tool_name IS NOT NULL " +
            "AND DATE(created_at) = CURDATE() " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "GROUP BY tool_name")
    List<Map<String, Object>> getToolTodayByTool();

    /** 工具总览：总调用、今日、成功数、平均耗时、有调用的工具数 */
    @Select("SELECT COUNT(*) AS total, " +
            "SUM(CASE WHEN DATE(created_at) = CURDATE() THEN 1 ELSE 0 END) AS today, " +
            "SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) AS successCalls, " +
            "ROUND(AVG(cost_ms)) AS avgCostMs, " +
            "COUNT(DISTINCT tool_name) AS activeTools " +
            "FROM call_logs WHERE action = 'TOOL' AND " + ToolPollPolicy.EXCLUDE_POLL_SQL)
    Map<String, Object> getToolOverview();

    /** 工具使用榜（按调用次数倒序） */
    @Select("SELECT tool_name AS toolName, COUNT(*) AS calls, " +
            "SUM(CASE WHEN is_poll = 0 THEN 1 ELSE 0 END) AS includedRows, " +
            "SUM(CASE WHEN is_poll IS NULL OR is_poll = 1 THEN 1 ELSE 0 END) AS excludedRows, " +
            "SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) AS successCalls, " +
            "ROUND(AVG(cost_ms)) AS avgCostMs, " +
            "MAX(cost_ms) AS maxCostMs, " +
            "MAX(created_at) AS lastCallAt, " +
            "COUNT(DISTINCT caller_name) AS callerCount " +
            "FROM call_logs " +
            "WHERE action = 'TOOL' AND tool_name IS NOT NULL " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY) " +
            "GROUP BY tool_name ORDER BY calls DESC")
    List<Map<String, Object>> getToolRanking(@Param("days") int days);

    /** 每日工具调用趋势（含当日活跃工具数）；按天×工具分组，供 Java 层按注册表过滤已下线工具。 */
    @Select("SELECT DATE(created_at) AS date, tool_name AS toolName, " +
            "COUNT(*) AS calls, " +
            "SUM(CASE WHEN is_poll = 0 THEN 1 ELSE 0 END) AS includedRows " +
            "FROM call_logs WHERE action = 'TOOL' AND tool_name IS NOT NULL " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "AND created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "GROUP BY DATE(created_at), tool_name ORDER BY date ASC")
    List<Map<String, Object>> getToolDailyTrendByTool(@Param("days") int days);

    /** 每日工具调用趋势（全量口径，未按注册表过滤；保留给需要原始曲线的调用方） */
    @Select("SELECT DATE(created_at) AS date, COUNT(*) AS calls, " +
            "COUNT(DISTINCT tool_name) AS tools " +
            "FROM call_logs WHERE action = 'TOOL' " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "AND created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) " +
            "GROUP BY DATE(created_at) ORDER BY date ASC")
    List<Map<String, Object>> getToolDailyTrend(@Param("days") int days);

    /** 按调用者（助手）分布 */
    @Select("SELECT caller_name AS callerName, COUNT(*) AS calls, " +
            "SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) AS successCalls " +
            "FROM call_logs WHERE action = 'TOOL' " +
            "AND " + ToolPollPolicy.EXCLUDE_POLL_SQL + " " +
            "AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY) " +
            "GROUP BY caller_name ORDER BY calls DESC")
    List<Map<String, Object>> getToolByAssistant(@Param("days") int days);

    /**
     * mail_start 的分段调用数，用于向页面/工具说明「排除了多少、真实读信还剩多少」。
     *
     * <p>polls = 明确轮询（is_poll=1）；realCalls = 明确真实读信（is_poll=0）；
     * unclassified = 部署前历史行（is_poll IS NULL，统计里也排除，见 {@link ToolPollPolicy}）。
     */
    @Select("SELECT " +
            "SUM(CASE WHEN is_poll = 1 THEN 1 ELSE 0 END) AS polls, " +
            "SUM(CASE WHEN is_poll = 0 THEN 1 ELSE 0 END) AS realCalls, " +
            "SUM(CASE WHEN is_poll IS NULL THEN 1 ELSE 0 END) AS unclassified " +
            "FROM call_logs WHERE action = 'TOOL' AND tool_name = '" + ToolPollPolicy.MAIL_START + "' " +
            "AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    Map<String, Object> getMailStartPollStats(@Param("days") int days);

    /**
     * 整体不计统计的工具（{@link ToolPollPolicy#DISPATCH_LIST}）在窗口内还剩多少**历史**埋点。
     *
     * <p>2026-11-19 起这个工具不再写新行（{@link com.exphub.service.ToolTelemetryPolicy}），
     * 所以这个数只会随时间下降；回执拿它说明「排除的是历史存量，不是漏统计」。
     */
    @Select("SELECT COUNT(*) AS calls, MAX(created_at) AS lastCallAt " +
            "FROM call_logs WHERE action = 'TOOL' AND tool_name = '" + ToolPollPolicy.DISPATCH_LIST + "' " +
            "AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    Map<String, Object> getStatsExcludedToolStats(@Param("days") int days);
}