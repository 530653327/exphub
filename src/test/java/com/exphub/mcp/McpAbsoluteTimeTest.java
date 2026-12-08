package com.exphub.mcp;

import com.exphub.entity.Doc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP 回执绝对时间统一守卫（W-20261205-000020）。
 *
 * <p>为什么必须纯函数 + 源码守卫：相对时间的失效是<b>静默</b>的 —— 编译不报错、回执也照出，
 * 只是模型拿到「21 天前」后拿自己那轮的「现在」去换算，轮内连续调用十几分钟就算错（#4583）。
 * 三件事必须钉死：格式本身、回执代码里不再拼相对时间、get_now 已下线不再暴露 @Tool。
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
    @DisplayName("get_now 已下线：ExpHubTools 不再有 getNow 方法，也不注册 @Tool(name=\"get_now\")")
    void getNowToolIsRemoved() throws Exception {
        assertThrows(NoSuchMethodException.class, () -> ExpHubTools.class.getMethod("getNow"),
                "get_now 已于 W-20261208-000001 下线，方法不能再暴露");
        String tools = Files.readString(
                Path.of("src/main/java/com/exphub/mcp/ExpHubTools.java"), StandardCharsets.UTF_8);
        assertFalse(tools.contains("@Tool(name = \"get_now\""),
                "源码里还有 get_now 的 @Tool 注册，工具数会回到 51：" + tools);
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
