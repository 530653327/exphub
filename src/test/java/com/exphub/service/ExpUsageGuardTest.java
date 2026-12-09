package com.exphub.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 经验使用埋点的源码守卫（派单 W-20261209-000024）。
 *
 * <p>行为测试（ExpUsageServiceTest）证明 service 内部正确；本类证明「工具真的接了线」——
 * 四类事件各自在对应 @Tool 方法里调用，且埋点不碰 ai_assistants.total_calls。
 * 这类连接很容易在后续改动中漏掉，编译不报错、运行也不报错，只是看板永远空着。
 */
class ExpUsageGuardTest {

    private static String read(String rel) throws IOException {
        return Files.readString(Path.of(rel), StandardCharsets.UTF_8);
    }

    /** 取某个方法体（从签名到下一个 @Tool 方法），避免全文匹配误命中注释或 @ToolParam */
    private static String methodBody(String src, String signature) {
        int from = src.indexOf(signature);
        if (from < 0) return "";
        int to = src.indexOf("@Tool(name", from + signature.length());
        return to < 0 ? src.substring(from) : src.substring(from, to);
    }

    @Test
    void allFourEventsAreWiredIntoTools() throws IOException {
        String src = read("src/main/java/com/exphub/mcp/ExpHubTools.java");

        String search = methodBody(src, "public String searchExperience(");
        assertTrue(search.contains("recordHit("), "search_experience 必须接 HIT 埋点");

        String detail = methodBody(src, "public String getExperienceDetail(");
        assertTrue(detail.contains("recordRead("), "get_experience_detail 必须接 READ 埋点");

        String batch = methodBody(src, "public String batchGet(");
        assertTrue(batch.contains("recordRead("), "batch_get 必须接 READ 埋点");

        String report = methodBody(src, "public String reportExperienceResult(");
        assertTrue(report.contains("recordFeedback("), "report_experience_result 必须接 FEEDBACK 埋点");
    }

    @Test
    void telemetryCallsAreWrappedInTryCatch() throws IOException {
        String src = read("src/main/java/com/exphub/mcp/ExpHubTools.java");
        // 每个埋点调用所在的方法体里必须有 try { ... catch —— 埋点绝不能影响工具返回。
        // 不按「调用前 N 字符」判断：HIT 调用前有个 for 循环，回溯窗口会被撑爆。
        String[][] targets = {
                {"public String searchExperience(", "recordHit("},
                {"public String getExperienceDetail(", "recordRead("},
                {"public String batchGet(", "recordRead("},
                {"public String reportExperienceResult(", "recordFeedback("}
        };
        for (String[] t : targets) {
            String body = methodBody(src, t[0]);
            assertTrue(body.contains(t[1]), t[0] + " 应含埋点调用 " + t[1]);
            assertTrue(body.contains("try {"), t[0] + " 的埋点必须在 try 块内");
            assertTrue(body.contains("catch (Exception ignored)"),
                    t[0] + " 的埋点必须有 catch 兜底");
        }
    }

    @Test
    void hitIsLimitedToTopTen() throws IOException {
        String svc = read("src/main/java/com/exphub/service/ExpUsageService.java");
        assertTrue(svc.contains("HIT_TOP_N = 10"), "前 10 条上限常量必须在");
        assertTrue(svc.contains("Math.min(docIds.size(), HIT_TOP_N)"), "HIT 循环必须按前 10 条截断");
    }

    @Test
    void loggingNeverTouchesTotalCalls() throws IOException {
        String svc = read("src/main/java/com/exphub/service/ExpUsageService.java");
        // 负向断言：扫原文，不许出现 total_calls / incrementTotal —— 埋点不与业务行混算
        assertFalse(svc.contains("total_calls"), "埋点不得碰 ai_assistants.total_calls");
        assertFalse(svc.contains("setTotalCalls"), "埋点不得写 total_calls");
        assertFalse(svc.contains("incrementTotal"), "埋点不得递增 total");
    }

    @Test
    void migrationGlobMatchesDeployScript() throws IOException {
        String deploy = read("deploy.sh");
        assertTrue(deploy.contains("sql/migrations/migration_2026*.sql"),
                "部署脚本必须自动执行 migration_2026*.sql，新增迁移才不会被漏跑");
        assertTrue(Files.exists(Path.of("sql/migrations/migration_20261209a_exp_usage.sql")),
                "经验使用埋点的迁移脚本必须存在");
    }

    @Test
    void pageRouteAndSidebarEntryExist() throws IOException {
        String page = read("src/main/java/com/exphub/controller/PageController.java");
        assertTrue(page.contains("@GetMapping(\"/exp-usage\")"), "看板页面路由必须存在");
        String sidebar = read("src/main/resources/templates/fragments/sidebar.html");
        assertTrue(sidebar.contains("@{/exp-usage}"), "侧边栏必须有看板入口");
        assertTrue(Files.exists(Path.of("src/main/resources/templates/exp-usage.html")), "看板模板必须存在");
    }
}
