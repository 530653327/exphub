package com.exphub.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W-20261209-000030 第一批守卫（B1 注册表过滤 / B3 排除配置化 / B5 归档防膨胀）。
 *
 * <p>这批改动的三种半成品都不会报错，只有数据说话时才暴露：
 * B1 只拆总数不拆榜 → mail_thread 继续霸榜；B3 只改配置不报口径不一致 →
 * 趋势和助手分布还按旧 SQL 口径；B5 只写归档不核对行数 → 删多一行就是丢数据。
 */
class CallLogBatchOneGuardTest {

    private static String read(String rel) throws Exception {
        Path p = Path.of(rel);
        assertTrue(Files.exists(p), "找不到源码：" + p.toAbsolutePath());
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    @AfterEach
    void resetPollConfig() {
        // 静态配置是进程级的，测完必须回到默认 mail_start，不能把污染带给别的测试
        ToolPollPolicy.configure(null, null, null);
    }

    // ===== B1：注册表过滤 =====

    @Test
    @DisplayName("B1 语义：已下线工具拆出去，当前工具的榜、总数、今日都不再混算")
    void retiredToolsAreCountedSeparately() throws Exception {
        String svc = read("src/main/java/com/exphub/service/ToolStatsService.java");
        assertTrue(svc.contains("List<Map<String, Object>> retiredTools = new ArrayList<>()"),
                "没有已下线工具清单：mail_thread 这类已删工具还会混进使用榜");
        assertTrue(svc.contains("overview.put(\"total\", currentTotal)")
                        && svc.contains("overview.put(\"retiredCalls\", retiredTotal)"),
                "总调用必须拆成「当前工具」与「已下线历史行」两个数");
        // 注册表过滤发生在加入榜之前
        int registryCheck = svc.indexOf("if (!registry.contains(name))");
        int rankingAdd = svc.indexOf("ranking.add(row)");
        assertTrue(registryCheck >= 0 && rankingAdd > registryCheck,
                "榜的构建必须先过注册表再 add：顺序反了等于没过滤");
        assertTrue(svc.contains("getToolDailyTrendByTool(days)"),
                "每日趋势没有按注册表过滤：已下线工具的历史行还会混进趋势线");
        assertTrue(svc.contains("todayCurrent") && svc.contains("todayRetiredCalls"),
                "「今日」也要拆口径，否则一个数里混着已下线工具的调用");
        // SQL 兜底没同步时的 Java 二次过滤：配置新增特例必须被 includedRows 兜住
        assertTrue(svc.contains("includedRows"), "没有 Java 二次过滤：配置新增按行排除工具后榜会被 SQL 旧口径放进来");
    }

    @Test
    @DisplayName("B1 守卫：get_tool_stats 回执必须显式给「已下线工具历史行」一节")
    void receiptListsRetiredToolsExplicitly() throws Exception {
        String tools = read("src/main/java/com/exphub/mcp/ExpHubTools.java");
        String body = SourceScan.methodBody(tools, "public String getToolStats(");
        assertTrue(body.contains("不计入统计的工具历史行"), "回执没单列已下线工具历史行");
        assertTrue(body.contains("历史行保留不删"), "必须说明历史行不删（是审计证据，不是脏数据）");
        assertTrue(body.contains("toolStatsService.getDashboard(d)"),
                "get_tool_stats 与页面必须共用同一份口径（ToolStatsService）");
    }

    // ===== B3：排除规则配置化 =====

    @Test
    @DisplayName("B3 语义：配置新增按行排除工具 → 生效、规则可读、口径不一致被报出来")
    void pollExclusionIsConfigurableWithMismatchReporting() {
        ToolPollPolicy.configure("mail_start, some_new_tool", "2026-12-09", "烛龙");
        assertTrue(ToolPollPolicy.isPollExcludedTool("some_new_tool"), "配置里的工具必须生效");
        assertEquals(java.util.List.of("some_new_tool"), ToolPollPolicy.sqlFallbackMismatch(),
                "SQL 兜底没同步的工具必须被报出来，不能静默当作已排除");
        String rules = ToolPollPolicy.rulesText();
        assertTrue(rules.contains("some_new_tool"), "规则清单漏了新工具");
        assertTrue(rules.contains("2026-12-09"), "生效时间丢了");
        assertTrue(rules.contains("烛龙"), "操作人丢了");
        assertTrue(rules.contains("按行排除"), "mode 丢了（读者分不清整体排除还是按行排除）");

        // explain 必须把口径不一致说出来 —— 光靠 Java 二次过滤，趋势/助手分布还在用旧口径
        String text = ToolPollPolicy.explain(0, 0, 0, 0, "", 7);
        assertTrue(text.contains("some_new_tool") && text.contains("EXCLUDE_POLL_SQL"),
                "口径不一致必须出现在共用说明里");
        // 恢复默认后不一致清零，不许残留
        ToolPollPolicy.configure(null, null, null);
        assertTrue(ToolPollPolicy.sqlFallbackMismatch().isEmpty(), "默认配置不该报口径不一致");
        assertTrue(ToolPollPolicy.isPollExcludedTool("mail_start"), "默认必须排除 mail_start");
        assertTrue(!ToolPollPolicy.isPollExcludedTool("some_new_tool"), "默认名单外的工具必须照常统计");
    }

    @Test
    @DisplayName("B3 守卫：SQL 兜底常量保留 + 正向写法（业务行 NULL 短路）不许被推翻")
    void sqlFallbackStaysPositiveAndCompiled() throws Exception {
        String policy = read("src/main/java/com/exphub/service/ToolPollPolicy.java");
        assertTrue(policy.contains("public static final String EXCLUDE_POLL_SQL ="),
                "SQL 兜底被移除：MyBatis @Select 拼不了运行时变量");
        String sql = ToolPollPolicy.EXCLUDE_POLL_SQL;
        assertTrue(sql.contains("tool_name IS NULL"), "业务行短路丢了（#3248 三值逻辑事故）");
        assertTrue(sql.contains("is_poll = 0"), "真实读信保留分支丢了");
    }

    // ===== B5：归档 =====

    @Test
    @DisplayName("B5 语义：先插归档 → 核对行数 → 再删主表，同事务；插入/删除数不符就抛异常")
    void archiveOrderIsInsertVerifyDelete() throws Exception {
        String svc = read("src/main/java/com/exphub/service/CallLogArchiveService.java");
        int insert = svc.indexOf("INSERT INTO call_logs_archive");
        int verify = svc.indexOf("归档插入数 ");
        int delete = svc.indexOf("DELETE c FROM call_logs c");
        assertTrue(insert >= 0 && verify > insert && delete > verify,
                "归档顺序必须是 插入 → 核对 → 删除；任何反序都可能丢数据");
        assertTrue(svc.contains("counts[2] != counts[0]"),
                "删除数也要核对：删除数与插入数不符必须回滚整批");
        assertTrue(svc.contains("NOT EXISTS (SELECT 1 FROM call_logs_archive"),
                "候选集必须排除已归档行：补跑时重复插入会碰唯一键或翻倍");
    }

    @Test
    @DisplayName("B5 守卫：归档任务写执行日志、异常吞掉不拖垮调度、默认关闭")
    void archiveRunIsLoggedAndGatedByConfig() throws Exception {
        String svc = read("src/main/java/com/exphub/service/CallLogArchiveService.java");
        assertTrue(svc.contains("INSERT INTO call_log_archive_run"), "执行日志没落库");
        // writeRun 在 finally 里，且自身吞异常：日志表坏了不能把归档变成静默失败
        assertTrue(svc.contains("finally {"), "运行日志必须写在 finally：失败路径也要留痕");
        assertTrue(svc.contains("@ConditionalOnProperty(prefix = \"exphub.call-log-archive\", name = \"enabled\", havingValue = \"true\")"),
                "归档任务必须默认关闭：DDL 确认窗口前自动跑就是动生产库");

        String yml = read("src/main/resources/application.yml");
        assertTrue(yml.contains("enabled: ${EXPHUB_CALL_LOG_ARCHIVE_ENABLED:false}"),
                "yml 默认值必须是 false（代码上的 ConditionalOnProperty 与它配套）");
        assertTrue(yml.contains("tool-retention-days"), "TOOL 行 90 天保留窗口没配置");
        assertTrue(yml.contains("biz-retention-days"), "业务行 2 年保留窗口没配置");
    }

    @Test
    @DisplayName("B5 DDL：迁移脚本与 init.sql 都有归档表 + 执行日志表；迁移不删任何历史行")
    void migrationAndInitCarryArchiveTables() throws Exception {
        String migration = read("sql/migrations/migration_20261209_call_logs_archive.sql");
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `call_logs_archive` LIKE `call_logs`"),
                "迁移没建归档表");
        assertTrue(migration.contains("archived_month"), "归档表缺归档月份列");
        assertTrue(migration.contains("call_log_archive_run"), "迁移没建执行日志表");
        assertTrue(!migration.toUpperCase().contains("DELETE FROM CALL_LOGS WHERE")
                        && !migration.toUpperCase().contains("DROP TABLE IF EXISTS `CALL_LOGS`"),
                "迁移脚本不许动主表任何行");

        String init = read("sql/init.sql");
        assertTrue(init.contains("call_logs_archive"), "init.sql 缺归档表：新装库跑不了归档任务");
        assertTrue(init.contains("call_log_archive_run"), "init.sql 缺执行日志表");
        assertTrue(init.contains("archived_month"), "init.sql 归档表缺 archived_month");
    }
}
