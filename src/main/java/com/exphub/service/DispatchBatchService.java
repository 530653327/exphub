package com.exphub.service;

import com.exphub.entity.DispatchHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 后台派单列表的批量动作（2026-11-28 W-20261128-000018）。
 *
 * <p><b>为什么不做 setStatus</b>：派单系统没有、也不许有「直接把状态改成 X」的接口
 * （#3323 第二节）。批量只是「对选中的单逐个执行一个既有动作」，每个动作仍然走
 * {@link DispatchService} 里那条单条路径的同一段代码，状态校验、事件流水、reviewer/verifier
 * 全部原样复用。这里一行 UPDATE 都不写。
 *
 * <p><b>为什么单独一个 Bean</b>：{@link DispatchService} 的单条动作都标了 {@code @Transactional}，
 * 但如果批量在同类里自己调自己，Spring 事务代理不会生效（self-invocation），
 * 一张失败会拖垮整批。放到独立 Bean 里逐单调用，才能做到「逐单独立提交」。
 *
 * <p><b>失败不抛</b>：单条返回 {@code Outcome.fail} 或抛异常，都记成「跳过 + 原因」，
 * 继续处理后面的单。整批只在参数层不合格（未知动作 / 空选 / 超上限 / 缺原因）时直接拒绝，
 * 并且不做任何写入。
 */
@Service
public class DispatchBatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchBatchService.class);

    /** 一次最多处理多少张。当前页最多 50 张，留一倍余量，防止有人绕过页面直接 POST 一个长名单。 */
    public static final int MAX_BATCH = 100;

    /** 单号最长多少字符。正常 W-yyyyMMdd-NNNNNN 是 17 位，超长的一律不当单号查询。 */
    private static final int MAX_ORDER_NO_LEN = 40;

    /** 单个结果里原因最多回显多少字，避免一张单的长文案把整条回执撑爆。 */
    private static final int MAX_REASON_ECHO = 160;

    /** 已闭环状态：已完成 / 已取消。单子已结束，批量动作一个都不该落到它们头上。 */
    private static final Set<String> CLOSED_STATUSES = Set.of(
            DispatchHeader.ST_DONE, DispatchHeader.ST_CANCELLED);

    @Autowired
    private DispatchService dispatchService;

    /** 四个允许批量的动作。没有「改状态」这个第五项，这是设计红线。 */
    public enum Action {
        APPROVE("APPROVE", "批量审核通过", false, false),
        VERIFY_PASS("VERIFY_PASS", "批量验收通过", false, false),
        VERIFY_REJECT("VERIFY_REJECT", "批量验收驳回", true, true),
        CANCEL("CANCEL", "批量取消整单", true, true);

        private final String code;
        private final String label;
        private final boolean requiresReason;
        private final boolean destructive;

        Action(String code, String label, boolean requiresReason, boolean destructive) {
            this.code = code;
            this.label = label;
            this.requiresReason = requiresReason;
            this.destructive = destructive;
        }

        public String code() { return code; }
        public String label() { return label; }
        public boolean requiresReason() { return requiresReason; }
        public boolean destructive() { return destructive; }

        /** 大小写不敏感；未知返回 null（调用方必须明确拒绝，不许猜一个默认动作）。 */
        public static Action of(String raw) {
            if (raw == null || raw.isBlank()) return null;
            String v = raw.trim().toUpperCase(Locale.ROOT);
            for (Action a : values()) {
                if (a.code.equals(v)) return a;
            }
            return null;
        }
    }

    /** 逐单结果：ok=false 就是「跳过」，message 必须写清为什么跳过。 */
    public record ItemResult(String orderNo, boolean ok, String message) {}

    /**
     * 整批结果。{@code accepted=false} 表示参数层就拒了、一张都没执行（items 为空，rejection 写原因）。
     * accepted=true 时 success + skipped == items.size()，rejection 为 null。
     */
    public record BatchResult(boolean accepted, String actionCode, String actionLabel,
                              List<ItemResult> items, int success, int skipped, String rejection) {

        public static BatchResult rejected(String actionCode, String actionLabel, String why) {
            return new BatchResult(false, actionCode, actionLabel, List.of(), 0, 0, why);
        }

        public static BatchResult executed(String actionCode, String actionLabel,
                                           List<ItemResult> items, int success) {
            return new BatchResult(true, actionCode, actionLabel, items, success,
                    items.size() - success, null);
        }

        /**
         * 回执文案（一个结果一个名字，不允许「部分失败却回一句成功」）。
         * 首行先给总数，后面逐单列出成功/跳过及原因。
         */
        public String receipt() {
            StringBuilder sb = new StringBuilder();
            if (!accepted) {
                return "批量操作未执行：" + (rejection == null ? "参数不合法。" : rejection);
            }
            if (success == 0) {
                sb.append('❌').append(" ").append(actionLabel).append("：0 单成功，")
                        .append(skipped).append(" 单跳过（没有任何一张被修改）");
            } else if (skipped == 0) {
                sb.append('✅').append(" ").append(actionLabel).append("：成功 ").append(success).append(" 单");
            } else {
                sb.append('⚠').append(" ").append(actionLabel).append("：成功 ").append(success)
                        .append(" 单，跳过 ").append(skipped).append(" 单（跳过的不进结果）");
            }
            for (ItemResult it : items) {
                sb.append('\n').append(it.ok() ? "✔ " : "⏭ ").append(it.orderNo()).append("：")
                        .append(clip(it.message()));
            }
            return sb.toString();
        }

        private static String clip(String s) {
            if (s == null) return "";
            String t = s.replace('\n', ' ').trim();
            return t.length() <= MAX_REASON_ECHO ? t : t.substring(0, MAX_REASON_ECHO) + "…";
        }
    }

    /**
     * 执行一次批量动作。
     *
     * @param actionCode APPROVE / VERIFY_PASS / VERIFY_REJECT / CANCEL（大小写不敏感）
     * @param orderNos   选中的单号；重复的只处理一次，空白项忽略
     * @param reason     取消原因 / 驳回理由（这两个动作必填，空着直接拒绝，不补默认值）
     */
    public BatchResult run(String actionCode, List<String> orderNos, String reason) {
        Action action = Action.of(actionCode);
        if (action == null) {
            return BatchResult.rejected(actionCode, "批量操作",
                    "未知动作「" + (actionCode == null ? "" : actionCode) + "」。只支持：审核通过 / 验收通过 / 验收驳回 / 取消整单。");
        }

        List<String> cleaned = cleanOrderNos(orderNos);
        if (cleaned.isEmpty()) {
            return BatchResult.rejected(action.code(), action.label(), "没有勾选任何单。");
        }
        if (cleaned.size() > MAX_BATCH) {
            return BatchResult.rejected(action.code(), action.label(),
                    "一次最多 " + MAX_BATCH + " 单，本次收到 " + cleaned.size() + " 单。请分批处理。");
        }

        String why = reason == null ? "" : reason.trim();
        if (action.requiresReason() && why.isEmpty()) {
            return BatchResult.rejected(action.code(), action.label(),
                    action == Action.CANCEL ? "批量取消必须填写统一原因。" : "批量验收驳回必须填写统一理由。");
        }

        List<ItemResult> items = new ArrayList<>(cleaned.size());
        int success = 0;
        for (String no : cleaned) {
            // 第二道闸：前端即使漏网（旧页面缓存 / 手工构造 POST），闭环单也在这里被拦下，
            // 不进入任何单条动作、不计入成功，回执逐单说明为什么跳过。
            DispatchHeader h = dispatchService.get(no);
            if (h != null && CLOSED_STATUSES.contains(h.getStatus())) {
                items.add(new ItemResult(no, false,
                        "单已" + DispatchService.statusLabel(h.getStatus()) + "（闭环），已过滤，不执行批量动作"));
                continue;
            }
            try {
                DispatchService.Outcome out = switch (action) {
                    case APPROVE -> dispatchService.approve(no, null);
                    case VERIFY_PASS -> dispatchService.verifyPass(no, null);
                    case VERIFY_REJECT -> dispatchService.verifyReject(no, why);
                    case CANCEL -> dispatchService.cancel(no, why);
                };
                if (out == null) {
                    items.add(new ItemResult(no, false, "服务未返回结果，请刷新确认状态"));
                    continue;
                }
                if (out.ok()) success++;
                items.add(new ItemResult(no, out.ok(), out.message()));
            } catch (Exception e) {
                // 逐单独立事务：这一张回滚了，后面的照跑。回执给异常类型，细节进日志。
                log.warn("DispatchBatchService.run: action={} order={} 执行异常，已跳过：{}",
                        action.code(), no, e.toString());
                items.add(new ItemResult(no, false,
                        "执行异常（" + e.getClass().getSimpleName() + "），该单已回滚，其余单继续"));
            }
        }

        BatchResult result = BatchResult.executed(action.code(), action.label(), items, success);
        log.info("DispatchBatchService.run: action={} 选中 {} 单，成功 {}，跳过 {}",
                action.code(), items.size(), result.success(), result.skipped());
        return result;
    }

    /**
     * 单号清洗：去空白、去重（保持勾选顺序）、丢掉明显不合法的值。
     * 去重是必须的 —— 同一个单号出现两次会执行两次动作，第二次必然失败并污染回执。
     */
    static List<String> cleanOrderNos(List<String> raw) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw) {
                if (s == null) continue;
                String t = s.trim();
                if (t.isEmpty() || t.length() > MAX_ORDER_NO_LEN) continue;
                set.add(t);
            }
        }
        return new ArrayList<>(set);
    }

    /**
     * 批量动作完成后回到哪。前端把当前地址（含筛选与页码）放进 returnTo，
     * 这里只允许后台派单页的两个前缀，防止被拿来当开放重定向。
     */
    public static String safeReturnTo(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if (s.isEmpty()) return fallback;
        boolean pc = s.equals("/dispatch") || s.startsWith("/dispatch?");
        boolean mobile = s.equals("/m/dispatch") || s.startsWith("/m/dispatch?");
        if (!pc && !mobile) return fallback;
        if (s.contains("//") || s.contains(":") || s.contains("\\") || s.contains("\r") || s.contains("\n")) {
            return fallback;
        }
        return s;
    }
}
