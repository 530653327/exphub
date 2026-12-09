package com.exphub.service;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 按行排除规则的运行时配置（W-20261209-000030 B3）。
 *
 * <p>只做一件事：把 yml 里的名单/生效时间/操作人交给 {@link ToolPollPolicy}，
 * 让切面、看板、MCP 回执、SQL 兜底判定共用同一份口径。
 * 配置缺失时 {@code ToolPollPolicy} 保持默认 mail_start，不会静默放开污染行。
 */
@Component
public class ToolPollRulePolicy {

    private final String raw;
    private final String effectiveAt;
    private final String operator;

    public ToolPollRulePolicy(
            @Value("${exphub.tool-stats.poll-excluded-tools:mail_start}") String raw,
            @Value("${exphub.tool-stats.poll-excluded-since:2026-11-15}") String effectiveAt,
            @Value("${exphub.tool-stats.poll-excluded-by:越哥}") String operator) {
        this.raw = raw;
        this.effectiveAt = effectiveAt;
        this.operator = operator;
    }

    @PostConstruct
    public void apply() {
        ToolPollPolicy.configure(raw, effectiveAt, operator);
    }
}
