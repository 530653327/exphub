package com.exphub.mcp;

import com.exphub.entity.Doc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP 回执绝对时间统一守卫（W-20261205-000020）。
 *
 * <p>为什么必须纯函数 + 源码守卫：相对时间的失效是<b>静默</b>的 —— 编译不报错、回执也照出，
 * 只是模型拿到「21 天前」后拿自己那轮的「现在」去换算，轮内连续调用十几分钟就算错（#4583）。
 * 三件事必须钉死：格式本身、get_now 工具确实零参数可全角色调用、回执代码里不再拼相对时间。
 */
class McpAbsoluteTimeTest {

    private static Doc docVerifiedDaysAgo(int days) {
        Doc d = new Doc();
        d.setId(42L);
        d.setLastVerifiedAt(LocalDateTime.now().minusDays(days));
        return d;
    }

    @Test
    @DisplayName("验证时间行 = 绝对时间 + UTC+8，不再出现「天前 / 今天」")
    void verifiedLineIsAbsolute() {
        Doc d = docVerifiedDaysAgo(3);
        String line = ExpHubTools.verifiedLine(d, false);
        assertTrue(line.contains(McpTimeFormat.abs(d.getLastVerifiedAt())), line);
        assertTrue(line.contains("UTC+8"), line);
        assertFalse(line.contains("天前"), line);
        assertFalse(line.contains("今天"), line);
    }

    @Test
    @DisplayName("now() 格式 YYYY-MM-DD HH:mm:ss UTC+8，两次调用不倒流")
    void nowIsAbsoluteAndFresh() {
        String a = McpTimeFormat.now();
        String b = McpTimeFormat.now();
        assertTrue(a.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} UTC\\+8"), a);
        assertTrue(b.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} UTC\\+8"), b);
        assertTrue(a.compareTo(b) <= 0, "两次现取不应倒流：" + a + " > " + b);
    }

    @Test
    @DisplayName("get_now 是零参数 @Tool；注册表不按角色过滤 → 全角色可见")
    void getNowIsZeroArgToolVisibleToAllRoles() throws Exception {
        var m = ExpHubTools.class.getMethod("getNow");
        assertEquals(0, m.getParameterCount(), "get_now 必须零参数，否则不同角色/schema 会拒");
        Tool t = m.getAnnotation(Tool.class);
        assertNotNull(t, "getNow 必须标 @Tool，否则不进 tools/list");
        assertEquals("get_now", t.name());
        String out = new ExpHubTools().getNow();
        assertTrue(out.contains(McpTimeFormat.now().substring(0, 19)), out);
        assertTrue(out.contains("UTC+8"), out);

        // ExpHub 的工具注册只扫描 @Tool，不做角色过滤 —— 这是「加入全部角色允许集”的落地方式
        String registry = Files.readString(
                Path.of("src/main/java/com/exphub/mcp/McpToolRegistry.java"), StandardCharsets.UTF_8);
        assertFalse(registry.contains("role"), "注册表出现角色过滤，get_now 可能被某角色拒：" + registry);
    }

    @Test
    @DisplayName("源码守卫：回执里不再拼「天前 / 小时前 / 分钟前 / 距今」")
    void noRelativeTimeLeftInReceiptCode() throws Exception {
        String tools = Files.readString(
                Path.of("src/main/java/com/exphub/mcp/ExpHubTools.java"), StandardCharsets.UTF_8);
        for (String bad : new String[]{"days + \" 天前\"", "\"距今 \"", "\" 小时前\"", "\" 分钟前\""}) {
            assertFalse(tools.contains(bad), "ExpHubTools 回执代码里还有相对时间拼接：" + bad);
        }
        String sim = Files.readString(
                Path.of("src/main/java/com/exphub/service/SimilarityService.java"), StandardCharsets.UTF_8);
        assertFalse(sim.contains("ofPattern(\"HH:mm:ss\")"), "索引时间回退成 HH:mm:ss —— 调用方又要猜是哪一天");
    }
}
