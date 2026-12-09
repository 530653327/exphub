package com.exphub.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;

/**
 * call_logs 按月归档（W-20261209-000030 B5）。
 *
 * <p>硬约束（来自 #13 归档章节 + #9 定时任务静默失败教训）：
 * <ol>
 *   <li>只搬历史副本，主表当前行语义不变；</li>
 *   <li><b>先插归档表 → 核对行数 → 再删主表</b>，同一事务，插入数不符就不删任何行；</li>
 *   <li>每次执行（成功或失败）写一行 {@code call_log_archive_run}，不许静默失败；</li>
 *   <li>默认关闭（{@code exphub.call-log-archive.enabled=false}），DDL 确认窗口前不自动跑。</li>
 * </ol>
 *
 * <p>保留窗口：TOOL 行 90 天、业务行 2 年，两类分开算；归档月份按「运行时的上个月」计，
 * 补跑历史月份可改 cron/手工调用同一个 {@link #archiveLastMonth()} 入口。
 */
@Component
@ConditionalOnProperty(prefix = "exphub.call-log-archive", name = "enabled", havingValue = "true")
public class CallLogArchiveService {

    private static final Logger log = LoggerFactory.getLogger(CallLogArchiveService.class);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Value("${exphub.call-log-archive.tool-retention-days:90}")
    private int toolRetentionDays;

    @Value("${exphub.call-log-archive.biz-retention-days:730}")
    private int bizRetentionDays;

    /**
     * 每月 1 日 02:00 跑上个月。开关默认 false；表不存在时只会把失败写进运行日志，
     * 不会拖垮应用启动或业务请求。
     */
    @Scheduled(cron = "${exphub.call-log-archive.cron:0 0 2 1 * *}")
    public void archiveLastMonth() {
        String month = YearMonth.from(LocalDate.now().minusMonths(1)).format(MONTH);
        long start = System.currentTimeMillis();
        int[] counts = new int[3]; // candidate / inserted / deleted
        String status = "SUCCESS";
        String error = null;
        try {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.executeWithoutResult(s -> archiveInTransaction(month, counts));
        } catch (Exception e) {
            status = "FAIL";
            error = cut(e.getMessage(), 480);
            log.error("ARCHIVE_JOB 归档失败 month={} candidate={} inserted={} deleted={} err={}",
                    month, counts[0], counts[1], counts[2], error, e);
        } finally {
            int cost = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - start);
            writeRun(month, counts[0], counts[1], counts[2], cost, status, error);
            log.info("ARCHIVE_JOB month={} status={} candidate={} inserted={} deleted={} costMs={}",
                    month, status, counts[0], counts[1], counts[2], cost);
        }
    }

    /** 同一事务里：计数 → 插归档 → 核对 → 删主表（顺序不可换）。 */
    private void archiveInTransaction(String month, int[] counts) {
        String cutoff = LocalDate.now().withDayOfMonth(1).atStartOfDay().toString();
        String toolCut = LocalDate.now().minusDays(toolRetentionDays).atStartOfDay().toString();
        String bizCut = LocalDate.now().minusDays(bizRetentionDays).atStartOfDay().toString();
        String pending = "created_at < ? "
                + "AND ((action = 'TOOL' AND created_at < ?) "
                + "OR ((action IS NULL OR action <> 'TOOL') AND created_at < ?)) "
                + "AND NOT EXISTS (SELECT 1 FROM call_logs_archive a WHERE a.id = call_logs.id)";

        Integer found = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM call_logs WHERE " + pending,
                Integer.class, cutoff, toolCut, bizCut);
        counts[0] = found == null ? 0 : found;
        if (counts[0] == 0) {
            return;
        }

        // 先插：ALWAYS 带 archived_month；列顺序显式写出，避免将来加列后错位。
        counts[1] = jdbcTemplate.update(
                "INSERT INTO call_logs_archive "
                        + "(id, api_key, caller_name, action, tool_name, cost_ms, success, keyword, hit_count, "
                        + "doc_id, doc_title, detail, is_poll, created_at, archived_month) "
                        + "SELECT id, api_key, caller_name, action, tool_name, cost_ms, success, keyword, hit_count, "
                        + "doc_id, doc_title, detail, is_poll, created_at, ? "
                        + "FROM call_logs WHERE " + pending,
                month, cutoff, toolCut, bizCut);

        // 核对：插入数不符 → 抛异常让 TransactionTemplate 回滚，主表一行不删。
        if (counts[1] != counts[0]) {
            throw new IllegalStateException("归档插入数 " + counts[1] + " ≠ 待归档数 " + counts[0]
                    + "，本轮不删主表任何行（month=" + month + "）");
        }

        counts[2] = jdbcTemplate.update(
                "DELETE c FROM call_logs c "
                        + "INNER JOIN call_logs_archive a ON a.id = c.id "
                        + "WHERE a.archived_month = ? AND c.created_at < ? "
                        + "AND ((c.action = 'TOOL' AND c.created_at < ?) "
                        + "OR ((c.action IS NULL OR c.action <> 'TOOL') AND c.created_at < ?))",
                month, cutoff, toolCut, bizCut);
        if (counts[2] != counts[0]) {
            throw new IllegalStateException("归档删除数 " + counts[2] + " ≠ 待归档数 " + counts[0]
                    + "，回滚整批，请人工核对（month=" + month + "）");
        }
    }

    /** 执行日志写入本身也要吞异常：日志表坏了不能把归档任务变成无人知晓的静默失败。 */
    private void writeRun(String month, int candidate, int inserted, int deleted,
                          int costMs, String status, String error) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO call_log_archive_run "
                            + "(archive_month, candidate_rows, inserted_rows, deleted_rows, cost_ms, status, error_msg) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    month, candidate, inserted, deleted, costMs, status, error);
        } catch (Exception e) {
            log.warn("ARCHIVE_JOB 运行日志写入失败 month={} err={}", month, e.getMessage());
        }
    }

    private static String cut(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max) + "…(截断,原" + s.length() + "字)";
    }
}
