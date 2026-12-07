package com.exphub.web;

import com.exphub.entity.DispatchHeader;
import com.exphub.service.DispatchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批量多选控件的**真渲染**守卫（W-20261128-000018）。
 *
 * <p>字符串断言源码看不出 Thymeleaf 表达式拼错：{@code th:attr="data-status=${o.status}"} 写坏、
 * 片段变量缺失，源码里照样有「batch」字样，线上却是 200 + 半截页。这里用真实模板引擎渲染整页。
 *
 * <p>「跨页勾选清空」在服务端的可验证形态是：**页面不做任何勾选持久化**。
 * 一旦有人加了 localStorage / sessionStorage 记住勾选，翻页后就会带着看不见的单执行动作 ——
 * 那正是这单要求堵的坑，所以这里直接断言这两种 API 不许出现在页面里。
 */
class DispatchBatchRenderTest {

    private static final String CTX_PATH = "/exphub";

    private static SpringTemplateEngine engine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        resolver.setCacheable(false);
        SpringTemplateEngine e = new SpringTemplateEngine();
        e.setTemplateResolver(resolver);
        return e;
    }

    private static WebContext context(String uri) {
        MockServletContext servletContext = new MockServletContext();
        MockHttpServletRequest request = new MockHttpServletRequest(servletContext);
        request.setContextPath(CTX_PATH);
        request.setRequestURI(CTX_PATH + uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        JakartaServletWebApplication webApp = JakartaServletWebApplication.buildApplication(servletContext);
        return new WebContext(webApp.buildExchange(request, response), Locale.SIMPLIFIED_CHINESE);
    }

    private static DispatchHeader order(String no, String status, String title) {
        DispatchHeader h = new DispatchHeader();
        h.setOrderNo(no);
        h.setTitle(title);
        h.setStatus(status);
        h.setOrigin(DispatchHeader.ORIGIN_AI);
        h.setCreator("阁主");
        h.setAssignee("烛龙");
        h.setPriority(3);
        h.setCreatedAt(LocalDateTime.of(2026, 11, 28, 10, 0));
        h.setUpdatedAt(LocalDateTime.of(2026, 11, 28, 10, 0));
        return h;
    }

    private static Map<String, String> labels() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String st : List.of("REVIEWING", "READY", "RUNNING", "CONFIRMING", "VERIFYING", "DONE", "CANCELLED")) {
            m.put(st, DispatchService.statusLabel(st));
        }
        return m;
    }

    private static Map<String, Long> counts() {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String st : List.of("REVIEWING", "READY", "RUNNING", "CONFIRMING", "VERIFYING", "DONE", "CANCELLED")) {
            m.put(st, 0L);
        }
        m.put("REVIEWING", 1L);
        m.put("RUNNING", 1L);
        return m;
    }

    /** PC 列表与 MobileController 共用的字段（两边 Controller 都往 Model 里放这些）。 */
    private static void common(WebContext ctx) {
        ctx.setVariable("orders", List.of(
                order("W-20261128-000001", DispatchHeader.ST_REVIEWING, "待审的单"),
                order("W-20261128-000002", DispatchHeader.ST_RUNNING, "进行中的单")));
        ctx.setVariable("labels", labels());
        ctx.setVariable("counts", counts());
        ctx.setVariable("status", "");
        ctx.setVariable("keyword", "");
        ctx.setVariable("milestone", "");
        ctx.setVariable("milestones", List.of("M1"));
        ctx.setVariable("releaseFlag", "");
        // 哨兵筛选（W-20261205-000022）：两个列表模板都读 assignees.isEmpty() 与 assignee，缺了渲染即 500
        ctx.setVariable("assignee", "");
        ctx.setVariable("assignees", List.of("烛龙", "白泽"));
        ctx.setVariable("total", 2L);
        ctx.setVariable("page", 1);
        ctx.setVariable("totalPages", 1);
        ctx.setVariable("from", 1);
        ctx.setVariable("to", 2);
        ctx.setVariable("size", 20);
        ctx.setVariable("pageSizes", DispatchService.PAGE_SIZE_CHOICES);
        ctx.setVariable("_csrf", null);
    }

    /** MobileController 额外往 Model 放的变量；PC 与手机共用的都在 common() 里。 */
    private static void commonMobile(WebContext ctx) {
        ctx.setVariable("title", "派单");
        ctx.setVariable("activeTab", "dispatch");
        ctx.setVariable("me", "管理员");
        ctx.setVariable("username", "admin");
        ctx.setVariable("lastLogin", "2026-11-28 10:00");
        ctx.setVariable("size", 10);
        ctx.setVariable("roles", DispatchService.ASSIGNABLE_ROLES);
        ctx.setVariable("projects", List.of());
        ctx.setVariable("suggestedVersion", "");
        ctx.setVariable("ownerKeyTail", "…9999");
    }

    @Test
    @DisplayName("PC 列表：每行 checkbox + 表头全选 + 四条批量动作按钮都真渲染")
    void pcListRendersCheckboxesAndBatchBar() {
        WebContext ctx = context("/dispatch");
        common(ctx);
        ctx.setVariable("active", "dispatch");
        ctx.setVariable("autoApprove", false);

        String html = engine().process("dispatch/list", ctx);

        assertTrue(html.contains("id=\"batch-all\""), "表头没有全选复选框");
        assertTrue(html.contains("全选当前页"), "全选没有说明「只选当前页」，容易被理解成跨页全选");

        long picks = count(html, "class=\"form-check-input batch-pick\"");
        assertTrue(picks == 2, "每行一个勾选框，期望 2 个，实际 " + picks);
        assertTrue(html.contains("form=\"batch-form\""), "勾选框没挂到批量表单（form 属性丢了，值提交不上去）");
        assertTrue(html.contains("data-status=\"REVIEWING\""), "REVIEWING 行的状态没进 data-status，前端无法算可用动作");
        assertTrue(html.contains("data-status=\"RUNNING\""), "RUNNING 行的状态没进 data-status");

        assertTrue(html.contains("id=\"batch-form\""), "缺少批量表单");
        assertTrue(html.contains("/exphub/dispatch/batch"), "批量表单没打到 /dispatch/batch");
        for (String action : List.of("APPROVE", "VERIFY_PASS", "VERIFY_REJECT", "CANCEL")) {
            assertTrue(html.contains("data-batch-action=\"" + action + "\""), "缺少批量动作按钮：" + action);
        }
        assertTrue(html.contains("data-need-status=\"REVIEWING\""), "审核按钮没声明需要 REVIEWING 状态");
        assertTrue(html.contains("data-need-status=\"VERIFYING\""), "验收按钮没声明需要 VERIFYING 状态");
        assertTrue(html.contains("data-need-reason=\"1\""), "取消/驳回按钮没标「必须填原因」");
        assertTrue(html.contains("id=\"batch-reason\""), "没有统一原因输入框");
        assertTrue(html.contains("id=\"batch-count\""), "没有「已选 N 单」计数");

        assertNoSelectionPersistence(html);
    }

    @Test
    @DisplayName("手机列表：卡片前 checkbox + 底部批量条 + 四个动作 option 都真渲染")
    void mobileListRendersCheckboxesAndBottomBar() {
        WebContext ctx = context("/m/dispatch");
        common(ctx);
        commonMobile(ctx);

        String html = engine().process("m/dispatch", ctx);

        long picks = count(html, "class=\"batch-pick checkbox checkbox-sm mt-4 shrink-0\"");
        assertTrue(picks == 2, "每张卡前一个勾选框，期望 2 个，实际 " + picks);
        assertTrue(html.contains("form=\"m-batch-form\""), "手机勾选框没挂到底部批量表单");
        assertTrue(html.contains("id=\"m-batch-all\""), "手机端没有「全选当前页」");
        assertTrue(html.contains("id=\"m-batch-form\""), "手机端没有固定底部批量条");
        assertTrue(html.contains("/exphub/m/dispatch/batch"), "手机批量表单没打到 /m/dispatch/batch");
        for (String action : List.of("APPROVE", "VERIFY_PASS", "VERIFY_REJECT", "CANCEL")) {
            assertTrue(html.contains("value=\"" + action + "\""), "手机端动作下拉缺选项：" + action);
        }
        // 手机屏小：四个动作收在下拉里，不铺四个按钮
        long buttons = count(html, "data-batch-action=\"");
        assertTrue(buttons == 0, "手机端又铺了桌面版按钮条，屏小会挤成两行");

        assertNoSelectionPersistence(html);
    }

    @Test
    @DisplayName("PC 列表：DONE/CANCELLED 行不渲染勾选框，可操作行与左侧留白样式都在")
    void closedOrdersHaveNoPickboxOnPc() {
        WebContext ctx = context("/dispatch");
        common(ctx);
        ctx.setVariable("orders", List.of(
                order("W-20261128-000001", DispatchHeader.ST_REVIEWING, "待审的单"),
                order("W-20261128-000002", DispatchHeader.ST_DONE, "已完成的单"),
                order("W-20261128-000003", DispatchHeader.ST_CANCELLED, "已取消的单")));
        ctx.setVariable("active", "dispatch");
        ctx.setVariable("autoApprove", false);

        String html = engine().process("dispatch/list", ctx);

        assertFalse(html.contains("data-status=\"DONE\""), "已完成行仍在渲染勾选框");
        assertFalse(html.contains("data-status=\"CANCELLED\""), "已取消行仍在渲染勾选框");
        assertTrue(html.contains("data-status=\"REVIEWING\""), "可操作行被误伤了");
        assertTrue(html.contains("已闭环，不可勾选"), "闭环行的占位说明没渲染");
        assertTrue(html.contains(".batch-col .form-check-input"), "缺少 checkbox 留白修正样式");
    }

    @Test
    @DisplayName("手机列表：DONE/CANCELLED 卡片不渲染勾选框，可操作卡片仍有且带左侧留白")
    void closedOrdersHaveNoPickboxOnMobile() {
        WebContext ctx = context("/m/dispatch");
        common(ctx);
        commonMobile(ctx);
        ctx.setVariable("orders", List.of(
                order("W-20261128-000001", DispatchHeader.ST_REVIEWING, "待审的单"),
                order("W-20261128-000002", DispatchHeader.ST_DONE, "已完成的单"),
                order("W-20261128-000003", DispatchHeader.ST_CANCELLED, "已取消的单")));

        String html = engine().process("m/dispatch", ctx);

        assertFalse(html.contains("data-status=\"DONE\""), "已完成卡片仍在渲染勾选框");
        assertFalse(html.contains("data-status=\"CANCELLED\""), "已取消卡片仍在渲染勾选框");
        assertEquals(1, count(html, "class=\"batch-pick checkbox checkbox-sm mt-4 shrink-0\""),
                "只剩可操作卡片该有勾选框");
        assertTrue(html.contains(".batch-pick { margin-left: 2px; }"), "手机端勾选框没有左侧留白");
    }

    /**
     * 勾选状态不许跨页/跨筛选持久化：页面上允许有主题 / PWA 提示用 localStorage（主题切换一直有），
     * 但不许把勾选写进去。直接盯「localStorage 语句里出现 batch 相关标识」这一种写法。
     */
    private static void assertNoSelectionPersistence(String html) {
        assertFalse(java.util.regex.Pattern
                        .compile("(?i)localStorage[^;\\n]{0,120}(batch|orderNos|selected|pick)")
                        .matcher(html).find(),
                "页面用 localStorage 存了勾选：翻页后会带上看不见的单执行动作");
        assertFalse(java.util.regex.Pattern
                        .compile("(?i)sessionStorage[^;\\n]{0,120}(batch|orderNos|selected|pick)")
                        .matcher(html).find(),
                "页面用 sessionStorage 存了勾选：跨页勾选不会被清空");
        assertFalse(html.contains("name=\"page\" value="), "勾选状态不该随翻页参数携带");
    }

    private static long count(String s, String needle) {
        long n = 0;
        int i = 0;
        while ((i = s.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}
