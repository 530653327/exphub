package com.exphub.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.exphub.entity.DispatchHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 派单列表哨兵（指派人）筛选守卫（W-20261205-000022）。盯住「读代码看不出来」的四件事：
 * assignee 与状态/关键词是「且」、空值不进筛选但进「全部」、等值而非模糊（模糊已在关键词里有一份，
 * 再模糊一次就会把「烛龙」筛成「烛龙/白虎/烛九阴」）、两端共用同一个 distinct 数据源。
 *
 * <p>与 {@link DispatchMilestoneFilterTest} 同一套路：不连库，直接看 QueryWrapper 生成的 WHERE 片段。
 */
class DispatchAssigneeFilterTest {

    private static String stripComments(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    private static QueryWrapper<DispatchHeader> filter(String status, String keyword, String assignee) {
        return DispatchService.buildFilter(null, status, null, keyword, null, null, assignee, null);
    }

    @Test
    @DisplayName("空哨兵不加任何 assignee 条件 —— 「全部哨兵」要看到所有单")
    void blankAssigneeAddsNoCondition() {
        assertEquals("", filter(null, null, null).getTargetSql());
        assertEquals("", filter(null, null, "   ").getTargetSql());
        // 即使状态、关键词都在，空 assignee 也不该往 WHERE 里塞 assignee 条件
        //（注意 keyword 本身就含 LIKE assignee，所以这里只能断言「没有等值条件」）
        String s = filter("DONE", "派单", "").getTargetSql();
        assertFalse(s.contains("assignee = "), "空哨兵仍产生了 assignee 等值条件：" + s);
    }

    @Test
    @DisplayName("非空哨兵是等值条件（不是 LIKE），且与状态/关键词是「且」关系")
    void assigneeIsEqAndAndedWithStatusAndKeyword() {
        QueryWrapper<DispatchHeader> onlyA = filter(null, null, "烛龙");
        assertTrue(onlyA.getTargetSql().contains("assignee = ?"),
                "哨兵应是等值匹配（下拉选的是完整名字）：" + onlyA.getTargetSql());

        String s = filter("DONE", "派单", "烛龙").getTargetSql();
        assertTrue(s.contains("assignee = ?"), "缺哨兵条件：" + s);
        assertTrue(s.contains("status = ?"), "缺状态条件：" + s);
        assertTrue(s.contains("title LIKE"), "缺关键词条件：" + s);
        // 关键词里本来就有一份 LIKE assignee（模糊搜），所以只允许出现一个等值条件、不许再加模糊版
        assertEquals(1, s.split("assignee = ", -1).length - 1,
                "assignee 等值条件出现了不止一次：" + s);
    }

    @Test
    @DisplayName("distinctAssignees 只取 assignee 一列、去重、去 NULL 去空串、按名称排序")
    void distinctAssigneesSource() throws Exception {
        String src = stripComments(Files.readString(
                Path.of("src/main/java/com/exphub/service/DispatchService.java"), StandardCharsets.UTF_8));
        assertTrue(src.contains("public List<String> distinctAssignees()"), "缺 distinctAssignees 方法");
        assertTrue(src.contains(".select(\"DISTINCT assignee\")"), "没有去重，或拉了整表字段");
        assertTrue(src.contains(".isNotNull(\"assignee\")"), "没排除 NULL");
        assertTrue(src.contains(".ne(\"assignee\", \"\")"), "没排除空串");
        assertTrue(src.contains(".sorted()"), "下拉选项要按名称排序");
    }

    @Test
    @DisplayName("PC 与手机列表页共用 distinctAssignees()，Controller 不各自拼 distinct")
    void bothPagesShareOneDistinctSource() throws Exception {
        String pc = stripComments(Files.readString(
                Path.of("src/main/java/com/exphub/controller/DispatchController.java"), StandardCharsets.UTF_8));
        String mobile = stripComments(Files.readString(
                Path.of("src/main/java/com/exphub/controller/MobileController.java"), StandardCharsets.UTF_8));
        assertTrue(pc.contains("distinctAssignees()"), "PC 列表页要调 distinctAssignees()");
        assertTrue(mobile.contains("distinctAssignees()"), "手机列表页要调 distinctAssignees()");
        assertFalse(pc.contains("select(\"DISTINCT assignee\")"), "Controller 不该自己拼一份 distinct 查询");
        assertFalse(mobile.contains("select(\"DISTINCT assignee\")"), "Controller 不该自己拼一份 distinct 查询");
    }

    @Test
    @DisplayName("旧 7 参 buildFilter 签名委托时 assignee 必须是 null —— MCP / 旧调用不能被悄悄过滤")
    void legacySignaturePassesNullAssignee() throws Exception {
        String src = stripComments(Files.readString(
                Path.of("src/main/java/com/exphub/service/DispatchService.java"), StandardCharsets.UTF_8));
        int i = src.indexOf("return buildFilter(role, status, orderNo, keyword, milestone, releaseFlag, null, apiKey);");
        assertTrue(i >= 0, "旧 7 参 buildFilter 必须以 assignee=null 委托到 8 参出口，否则旧调用会被误筛");
    }
}
