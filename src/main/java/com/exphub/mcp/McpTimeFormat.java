package com.exphub.mcp;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * MCP 回执绝对时间统一口径（W-20261205-000020）。
 *
 * <p><b>为什么不再写相对时间</b>：忆阁每轮只在开头注入一次当前时间，轮内连续调用工具可能过去十几分钟，
 * 模型拿着开头那一刻去换算「21 天前 / 距今 3 分钟」会把一小时前说成昨天（#4583 实测）。
 * 回执里给出<b>绝对时间点 + UTC+8 标识</b>，模型直接读，不需要拿自己的「现在」做基准换算；
 * 需要对比当前时刻时由调用方自行现取，不信回执生成那一刻算出的秒数差。
 * get_now 工具已于 W-20261208-000001 下线，不再通过服务端工具提供当前时刻。
 *
 * <p><b>时区显式声明</b>：{@link #ZONE} 写死 Asia/Shanghai，不用 JVM 默认时区 ——
 * 容器时区不可控，依赖默认值会随部署环境漂移。
 */
public final class McpTimeFormat {

    /** 时区显式声明，不依赖容器/JVM 默认 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 回执绝对时间格式：YYYY-MM-DD HH:mm:ss */
    public static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 时区标识后缀，任何绝对时间都带，避免调用方猜时区 */
    public static final String ZONE_LABEL = " UTC+8";

    private McpTimeFormat() {}

    /**
     * 服务器当前时间，每次现取、显式时区。「数据时间」行用这一处；get_now 工具已下线。
     * 连续两次调用的秒数可能不同 —— 这正是「不是缓存」的证据。
     */
    public static String now() {
        return LocalDateTime.now(ZONE).format(TS) + ZONE_LABEL;
    }

    /** 库里读到的时间 → 绝对时间；null 明确写「未记录」，不返回空串 */
    public static String abs(LocalDateTime t) {
        return t == null ? "（未记录）" : t.format(TS) + ZONE_LABEL;
    }

    /**
     * 只有日期粒度的时间（如按日记录的验证时间）→ 绝对时间。
     * 补 00:00:00 是为了口径统一：时分秒为 0 表示该日整天，不是精确到秒的采样。
     */
    public static String abs(LocalDate d) {
        return d == null ? "（未记录）" : d.atStartOfDay().format(TS) + ZONE_LABEL;
    }
}
