package com.exphub.service;

import com.exphub.mapper.CallLogMapper;
import com.exphub.mcp.McpToolRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具使用统计。数据来源：call_logs 中 action='TOOL' 的行（由 ToolCallAspect 写入）。
 *
 * 核心价值：把「已注册但零调用」的工具显式列出来——这是判断能否精简工具的依据。
 * 只看有调用的工具永远发现不了僵尸工具，必须拿 McpToolRegistry（代码里真实存在的工具）
 * 和 call_logs（实际被调用的工具）做差集。
 */
@Service
public class ToolStatsService {

    /** 低频阈值：窗口内调用数不超过该值即视为低频（提示观察，不建议直接删） */
    private static final int LOW_FREQ_THRESHOLD = 3;

    @Autowired
    private CallLogMapper callLogMapper;

    @Autowired
    private McpToolRegistry toolRegistry;

    @Autowired(required = false)
    private ToolTelemetryPolicy telemetryPolicy;

    /**
     * 看板全量数据。
     *
     * @param days 统计窗口天数
     */
    public Map<String, Object> getDashboard(int days) {
        Map<String, Object> out = new HashMap<>();

        // 1. 总览。总调用必须是「当前工具」一个数，「已下线历史行」另一个数 ——
        // 混在一起会把 mail_thread 这种已经删掉的工具算进今天的工具使用量（W-20261209-000030 B1）。
        Map<String, Object> overview = callLogMapper.getToolOverview();
        if (overview == null) {
            overview = new HashMap<>();
        }
        int registrySize = toolRegistry.size();
        Set<String> registry = toolRegistry.getTools().keySet();

        // 全量按工具分组：既用于拆口径，又用于 SQL 兜底没同步时的 Java 二次过滤。
        List<Map<String, Object>> allTotals = callLogMapper.getToolTotalsByTool();
        long currentTotal = 0;
        long retiredTotal = 0;
        long currentSuccess = 0;
        long weightedCost = 0;
        List<Map<String, Object>> retiredTools = new ArrayList<>();
        for (Map<String, Object> row : allTotals == null ? List.<Map<String, Object>>of() : allTotals) {
            String name = str(row.get("toolName"));
            long calls = toLong(row.get("calls"));
            long included = toLong(row.get("includedRows"));
            long effective = ToolPollPolicy.isPollExcludedTool(name) ? included : calls;
            if (!registry.contains(name)) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("toolName", name);
                r.put("calls", effective);
                r.put("lastCallAtText", formatTime(row.get("lastCallAt")));
                retiredTools.add(r);
                retiredTotal += effective;
            } else {
                currentTotal += effective;
                // successCalls 仍取 SQL 实算；配置新增特例时 SQL 未同步，用 includedRows 作为成功上限兜底。
                currentSuccess += Math.min(toLong(row.get("successCalls")), effective);
                weightedCost += toLong(row.get("avgCostMs")) * effective;
            }
        }
        overview.put("total", currentTotal);
        overview.put("retiredCalls", retiredTotal);
        overview.put("retiredToolCount", retiredTools.size());
        overview.put("successCalls", currentSuccess);
        overview.put("avgCostMs", currentTotal > 0 ? Math.round(weightedCost * 1.0 / currentTotal) : 0L);

        // 今日：同样按注册表拆开，不与已下线历史行混算。
        long todayCurrent = 0;
        long todayRetired = 0;
        List<Map<String, Object>> todayRows = callLogMapper.getToolTodayByTool();
        if (todayRows != null) {
            for (Map<String, Object> row : todayRows) {
                String name = str(row.get("toolName"));
                long calls = toLong(row.get("calls"));
                if (ToolPollPolicy.isPollExcludedTool(name)) calls = toLong(row.get("includedRows"));
                if (registry.contains(name)) todayCurrent += calls;
                else todayRetired += calls;
            }
        }
        overview.put("today", todayCurrent);
        overview.put("todayRetiredCalls", todayRetired);

        long activeTools = countActiveTools(registry, allTotals);
        overview.put("activeTools", activeTools);
        overview.put("registrySize", registrySize);
        overview.put("zeroTools", Math.max(0, registrySize - activeTools));
        overview.put("successRate", currentTotal > 0
                ? Math.round(currentSuccess * 1000.0 / currentTotal) / 10.0 : 0.0);
        // 注册表里有、但按口径整体不计统计的工具（mail_start 历史轮询 / dispatch_list 不写埋点）。
        // 不单独说清楚的话，「有过调用 x / 注册 y」会被读成「有工具零调用」，而零调用清单里又没有它。
        int statsExcludedTools = 0;
        for (String t : toolRegistry.getTools().keySet()) {
            if (ToolPollPolicy.isPollExcludedTool(t) || ToolPollPolicy.isStatsExcludedTool(t)) {
                statsExcludedTools++;
            }
        }
        overview.put("statsExcludedTools", statsExcludedTools);

        // 2. 工具使用榜（窗口内）。先做 Java 二次过滤，再按注册表去掉已下线工具 ——
        // SQL 的 EXCLUDE_POLL_SQL 是编译期兜底，配置新增特例时这里兜住榜。
        List<Map<String, Object>> rawRanking = callLogMapper.getToolRanking(days);
        List<Map<String, Object>> ranking = new ArrayList<>();
        List<Map<String, Object>> retiredWindow = new ArrayList<>();
        Set<String> called = new LinkedHashSet<>();
        long windowTotal = 0;
        for (Map<String, Object> row : rawRanking) {
            String name = str(row.get("toolName"));
            long calls = toLong(row.get("calls"));
            if (ToolPollPolicy.isPollExcludedTool(name)) {
                calls = toLong(row.get("includedRows"));
            }
            row.put("calls", calls);
            if (!registry.contains(name)) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("toolName", name);
                r.put("calls", calls);
                r.put("lastCallAtText", formatTime(row.get("lastCallAt")));
                retiredWindow.add(r);
                continue;
            }
            ranking.add(row);
            windowTotal += calls;
            called.add(name);
            long ok = toLong(row.get("successCalls"));
            row.put("successRate", calls > 0 ? Math.round(ok * 1000.0 / calls) / 10.0 : 0.0);
            // 状态标签：给看板做视觉标记
            String level;
            if (calls == 0) {
                level = "zero";
            } else if (calls <= LOW_FREQ_THRESHOLD) {
                level = "low";
            } else {
                level = "active";
            }
            row.put("level", level);
            // 时间统一格式化为字符串，避免模板处理 Timestamp 类型差异
            row.put("lastCallAtText", formatTime(row.get("lastCallAt")));
        }
        // 占比（用于表格里的条形图）
        for (Map<String, Object> row : ranking) {
            long calls = toLong(row.get("calls"));
            row.put("share", windowTotal > 0 ? Math.round(calls * 1000.0 / windowTotal) / 10.0 : 0.0);
        }

        // 3. 零调用工具（注册表 - 实际调用）
        List<Map<String, Object>> zeroTools = new ArrayList<>();
        for (Map.Entry<String, String> entry : toolRegistry.getTools().entrySet()) {
            // 按口径不计统计的工具整体不进使用榜，也不该被当成「零调用」——
            // mail_start 是历史上调用量最大的、dispatch_list 是每回合都调的，
            // 把它们列进精简候选会直接把人带偏。不写埋点后 dispatch_list 更会「看起来零调用」。
            if (ToolPollPolicy.isPollExcludedTool(entry.getKey())
                    || ToolPollPolicy.isStatsExcludedTool(entry.getKey())) {
                continue;
            }
            // 配置里「不写埋点」的工具同样不算零调用：它没写行是因为「每次调用都不携带判断价值」，
            // 不是「没人调用」。把它列成精简候选是彻底误导。
            if (telemetryPolicy != null && telemetryPolicy.isSkipped(entry.getKey())) {
                continue;
            }
            if (!called.contains(entry.getKey())) {
                Map<String, Object> m = new HashMap<>();
                m.put("toolName", entry.getKey());
                m.put("description", shorten(entry.getValue(), 60));
                zeroTools.add(m);
            }
        }

        // 零调用卡片的数字必须与下面清单同源：先减掉了轮询工具再算，避免「卡片写 1、清单 0 条」
        overview.put("zeroTools", zeroTools.size());

        // 4. 被排除的调用（页面与 get_tool_stats 共用同一句话）
        Map<String, Object> excluded = callLogMapper.getMailStartPollStats(days);
        if (excluded == null) {
            excluded = new HashMap<>();
        }
        long polls = toLong(excluded.get("polls"));
        long realCalls = toLong(excluded.get("realCalls"));
        long unclassified = toLong(excluded.get("unclassified"));

        Map<String, Object> statsExcluded = callLogMapper.getStatsExcludedToolStats(days);
        long dispatchCalls = statsExcluded == null ? 0L : toLong(statsExcluded.get("calls"));
        String dispatchLastAt = formatTime(statsExcluded == null ? null : statsExcluded.get("lastCallAt"));
        if ("-".equals(dispatchLastAt)) {
            dispatchLastAt = "";
        }

        excluded.put("polls", polls);
        excluded.put("realCalls", realCalls);
        excluded.put("unclassified", unclassified);
        excluded.put("dispatchListCalls", dispatchCalls);
        excluded.put("dispatchListLastAt", dispatchLastAt);
        excluded.put("skipTelemetry", telemetryPolicy == null
                ? List.<String>of()
                : telemetryPolicy.skipped());
        excluded.put("since", LocalDateTime.now().minusDays(days)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        excluded.put("text", ToolPollPolicy.explain(polls, realCalls, unclassified,
                dispatchCalls, dispatchLastAt, days));
        excluded.put("rulesText", ToolPollPolicy.rulesText());
        excluded.put("sqlMismatch", ToolPollPolicy.sqlFallbackMismatch());

        out.put("overview", overview);
        out.put("ranking", ranking);
        out.put("zeroTools", zeroTools);
        out.put("retiredTools", retiredTools);
        out.put("retiredWindow", retiredWindow);
        // 兼容旧模板字段：已下线工具名（新页面用 retiredWindow 带条数和时间）
        List<String> retiredNames = new ArrayList<>();
        for (Map<String, Object> r : retiredWindow) retiredNames.add(str(r.get("toolName")));
        out.put("unknownCalled", retiredNames);
        // 每日趋势：按天×工具取回后在 Java 层按注册表过滤，已下线工具不再混进趋势线
        // （SQL 的 EXCLUDE_POLL_SQL 只挡轮询/停写埋点，挡不住 mail_thread 这类已删工具）。
        List<Map<String, Object>> trendRaw = callLogMapper.getToolDailyTrendByTool(days);
        List<Map<String, Object>> trend = new ArrayList<>();
        if (trendRaw != null) {
            Map<String, Map<String, Object>> byDate = new LinkedHashMap<>();
            for (Map<String, Object> row : trendRaw) {
                String name = str(row.get("toolName"));
                long calls = toLong(row.get("calls"));
                if (ToolPollPolicy.isPollExcludedTool(name)) calls = toLong(row.get("includedRows"));
                if (!registry.contains(name) || calls == 0) continue;
                String date = str(row.get("date"));
                Map<String, Object> day = byDate.computeIfAbsent(date, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("date", k);
                    m.put("calls", 0L);
                    m.put("tools", 0L);
                    return m;
                });
                day.put("calls", toLong(day.get("calls")) + calls);
                day.put("tools", toLong(day.get("tools")) + 1);
            }
            trend.addAll(byDate.values());
        }
        out.put("trend", trend);
        out.put("byAssistant", callLogMapper.getToolByAssistant(days));
        out.put("excluded", excluded);
        out.put("days", days);
        out.put("lowFreqThreshold", LOW_FREQ_THRESHOLD);
        return out;
    }

    private static long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** 有调用且仍在注册表里的工具数（零调用卡片与榜单同源） */
    private static long countActiveTools(Set<String> registry, List<Map<String, Object>> totals) {
        long n = 0;
        if (totals == null) return 0L;
        for (Map<String, Object> row : totals) {
            String name = str(row.get("toolName"));
            if (!registry.contains(name)) continue;
            long calls = toLong(row.get("calls"));
            if (ToolPollPolicy.isPollExcludedTool(name)) calls = toLong(row.get("includedRows"));
            if (calls > 0) n++;
        }
        return n;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 把 JDBC 返回的各种时间类型统一成 yyyy-MM-dd HH:mm；空值返回 "-" */
    private static String formatTime(Object v) {
        if (v == null) return "-";
        String s = String.valueOf(v);
        // java.sql.Timestamp -> "2026-10-24 20:30:00.0"
        if (s.length() >= 16) {
            return s.substring(0, 16);
        }
        return s;
    }
}
