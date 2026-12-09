package com.exphub.service;

import com.exphub.entity.Doc;
import com.exphub.entity.ExpUsageLog;
import com.exphub.interceptor.ApiKeyInterceptor;
import com.exphub.mapper.DocMapper;
import com.exphub.mapper.ExpUsageDailyMapper;
import com.exphub.mapper.ExpUsageLogMapper;
import com.exphub.mcp.MailIdentity;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 经验使用埋点（派单 W-20261209-000024）。
 *
 * <p>把「哪条经验真被用过」的信号下沉到 doc 粒度，三类事件写 exp_usage_log（只追加）：
 * <ul>
 *   <li>{@link #recordHit} — search_experience 返回后落命中 doc + 排名（只记前 10 条）</li>
 *   <li>{@link #recordRead} — get_experience_detail / batch_get 落被点开的 doc</li>
 *   <li>{@link #recordFeedback} — report_experience_result 落结构化「帮没帮上」</li>
 * </ul>
 *
 * <p><b>两条铁律（写死，改前先读 AGENTS.md）：</b>
 * <ol>
 *   <li>埋点是纯副作用：任何异常一律吞掉只记 warn，绝不影响工具返回。写库走 REQUIRES_NEW
 *       独立事务，主业务回滚不带走埋点、埋点失败也不拖垮主业务。</li>
 *   <li>不碰助手的累计调用计数列（业务 SEARCH/CREATE 单独累加），埋点只写自己的表。</li>
 * </ol>
 *
 * <p>量级（2026-12-09 现查近 7 天 call_logs）：search 111/天 × 前 10 条 = 1110 HIT/天，
 * READ 约 190/天，合计约 1300 行/天 ≈ 47 万行/年。明细保留 90 天，按天汇总表长期保留。
 */
@Service
public class ExpUsageService {

    private static final Logger log = LoggerFactory.getLogger(ExpUsageService.class);

    /** 列宽上限，与 exp_usage_log 表结构一致；写入前截断（照 CallLogWriter 做法） */
    private static final int EVENT_TYPE_MAX = 16;
    private static final int BATCH_ID_MAX = 40;
    private static final int QUERY_MAX = 200;
    private static final int ASSISTANT_MAX = 100;
    private static final int ROLE_MAX = 32;

    /** HIT 只记前 10 条：第 11 名以后没人看，记了只是灌库（单子硬要求） */
    public static final int HIT_TOP_N = 10;

    /** 看板窗口白名单（天） */
    private static final int[] ALLOWED_WINDOWS = {7, 30, 90};

    @Autowired
    private ExpUsageLogMapper logMapper;

    @Autowired
    private ExpUsageDailyMapper dailyMapper;

    @Autowired(required = false)
    private DocMapper docMapper;

    // ==================== 埋点写入（永不抛异常） ====================

    /**
     * 记录一次搜索命中的前 N 条。batchId 由调用方生成（一次 search 一个批次），
     * rankNo 用「全局展示位次」（fromIdx + 1 起），与回执里的顺序一致。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordHit(String batchId, List<Long> docIds, int firstRank, String query) {
        try {
            if (docIds == null || docIds.isEmpty()) {
                return;
            }
            String batch = cut(batchId, BATCH_ID_MAX);
            String q = cut(query, QUERY_MAX);
            String assistant = currentAssistant();
            String role = currentRole();
            int n = Math.min(docIds.size(), HIT_TOP_N);
            for (int i = 0; i < n; i++) {
                Long docId = docIds.get(i);
                if (docId == null) continue;
                ExpUsageLog row = new ExpUsageLog();
                row.setEventType("HIT");
                row.setBatchId(batch);
                row.setDocId(docId);
                row.setRankNo(firstRank + i);
                row.setQueryText(q);
                row.setAssistant(assistant);
                row.setRole(role);
                row.setCreatedAt(LocalDateTime.now());
                safeInsert(row);
            }
        } catch (Exception e) {
            log.warn("exp_usage HIT 埋点失败（已忽略，不影响搜索）: err={}", e.getMessage());
        }
    }

    /** 记录一次点开（get_experience_detail / batch_get）。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRead(Long docId) {
        try {
            if (docId == null) return;
            ExpUsageLog row = new ExpUsageLog();
            row.setEventType("READ");
            row.setDocId(docId);
            row.setAssistant(currentAssistant());
            row.setRole(currentRole());
            row.setCreatedAt(LocalDateTime.now());
            safeInsert(row);
        } catch (Exception e) {
            log.warn("exp_usage READ 埋点失败（已忽略，不影响读取）: err={}", e.getMessage());
        }
    }

    /** 记录一次结果反馈（helpful=true/false）。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFeedback(Long docId, boolean helpful) {
        try {
            if (docId == null) return;
            ExpUsageLog row = new ExpUsageLog();
            row.setEventType("FEEDBACK");
            row.setDocId(docId);
            row.setHelpful(helpful ? 1 : 0);
            row.setAssistant(currentAssistant());
            row.setRole(currentRole());
            row.setCreatedAt(LocalDateTime.now());
            safeInsert(row);
        } catch (Exception e) {
            log.warn("exp_usage FEEDBACK 埋点失败（已忽略，不影响反馈）: err={}", e.getMessage());
        }
    }

    /** 单行 insert 的最后一道路障：吞掉一切异常，埋点丢了无所谓。 */
    private void safeInsert(ExpUsageLog row) {
        try {
            logMapper.insert(row);
        } catch (Exception e) {
            log.warn("exp_usage_log insert 失败（已忽略）: event={} doc={} err={}",
                    row.getEventType(), row.getDocId(), e.getMessage());
        }
    }

    // ==================== 看板查询 ====================

    /**
     * 组装看板数据。查询前先 rollup（吞异常：聚合失败也不能让看板打不开），
     * days 走白名单 7/30/90，非法值回落到 30。
     */
    public Map<String, Object> getDashboard(int days) {
        int window = normalizeWindow(days);
        try {
            logMapper.rollupDaily();
        } catch (Exception e) {
            log.warn("exp_usage 按天聚合失败（看板读已有汇总）: err={}", e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", window);
        try {
            Map<String, Object> overview = new LinkedHashMap<>(dailyMapper.overview(window));
            // 「从未被搜出过」的活跃经验数：ACTIVE 总数 − 窗口内被 HIT 过的 doc 数。
            // 后者更值得关注（说明搜索召不回来），口径写进页面，避免被误读成「没人用的经验」。
            long activeTotal = countActiveDocs();
            long hitDocs = countHitDocs(window);
            overview.put("activeTotal", activeTotal);
            overview.put("neverHitDocs", Math.max(0, activeTotal - hitDocs));
            out.put("overview", overview);
        } catch (Exception e) {
            log.warn("exp_usage overview 查询失败: err={}", e.getMessage());
            out.put("overview", new HashMap<>());
        }
        List<Map<String, Object>> ranking = safeList(() -> dailyMapper.usageRanking(window, 50));
        for (Map<String, Object> row : ranking) {
            Double rate = conversionRate(row.get("hits"), row.get("reads"));
            row.put("conversionRate", rate);
            row.put("conversionRateText", rate == null ? null : String.valueOf(rate));
        }
        out.put("ranking", ranking);
        out.put("hitButNoRead", safeList(() -> dailyMapper.hitButNoRead(window, 30)));
        out.put("readButNoHit", safeList(() -> dailyMapper.readButNoHit(window, 30)));
        out.put("trend", safeList(() -> dailyMapper.dailyTrend(window)));
        try {
            out.put("earliestAt", logMapper.earliestAt());
            out.put("logTotal", logMapper.countAll());
        } catch (Exception e) {
            out.put("earliestAt", null);
            out.put("logTotal", 0L);
        }
        return out;
    }

    private long countActiveDocs() {
        if (docMapper == null) return 0L;
        try {
            return docMapper.selectCount(new QueryWrapper<Doc>().eq("status", "ACTIVE"));
        } catch (Exception e) {
            log.warn("exp_usage 统计活跃经验数失败: err={}", e.getMessage());
            return 0L;
        }
    }

    private long countHitDocs(int days) {
        try {
            Long v = dailyMapper.hitDocCount(days);
            return v == null ? 0L : v;
        } catch (Exception e) {
            log.warn("exp_usage 统计被搜出经验数失败: err={}", e.getMessage());
            return 0L;
        }
    }

    /** 转化率（被点开 / 被搜出），百分数保留 1 位；分母为 0 返回 null（页面显示「—」）。 */
    public static Double conversionRate(Object hits, Object reads) {
        long h = toLong(hits);
        long r = toLong(reads);
        if (h <= 0) return null;
        return Math.round(r * 1000.0 / h) / 10.0;
    }

    /** days 白名单：只认 7 / 30 / 90，非法回落 30。 */
    static int normalizeWindow(int days) {
        for (int w : ALLOWED_WINDOWS) {
            if (days == w) return w;
        }
        return 30;
    }

    private List<Map<String, Object>> safeList(java.util.function.Supplier<List<Map<String, Object>>> q) {
        try {
            List<Map<String, Object>> r = q.get();
            return r == null ? new ArrayList<>() : r;
        } catch (Exception e) {
            log.warn("exp_usage 看板查询失败（返回空清单）: err={}", e.getMessage());
            return new ArrayList<>();
        }
    }

    // ==================== 身份与截断 ====================

    /** 助手名：Key 绑定名，取不到记「未知」（身份缺失不阻断埋点）。 */
    private String currentAssistant() {
        try {
            var a = ApiKeyInterceptor.getCurrentAssistant();
            if (a != null && a.getAssistantName() != null) {
                return cut(a.getAssistantName(), ASSISTANT_MAX);
            }
        } catch (Exception ignored) {
        }
        return "未知";
    }

    /** 角色正名：来自 x-exphub-role 头，取不到留空（非所有调用方都配了角色）。 */
    private String currentRole() {
        try {
            return cut(MailIdentity.role(), ROLE_MAX);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 截断到 max 字符，超长留省略标记；query 截断不切断代理对（照 CallLogWriter 口径）。 */
    static String cut(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        int keep = Math.max(0, max - 8);
        return s.substring(0, keep) + "…(截断)";
    }

    private static long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return 0L;
        }
    }
}
