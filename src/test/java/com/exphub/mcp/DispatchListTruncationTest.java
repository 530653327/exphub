package com.exphub.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `dispatch_list` 的分页自证（2026-11-19 建，2026-12-05 W-20261205-000019 补 offset 翻页）。
 *
 * <p>背景：`dispatch_list` 原来只有 `limit`（上限 50）、**没有 offset**，库里 197 张单只能看前 50。
 * 现在加了 offset：回执必须给出「下一页 offset + 剩余总数」，照抄即可翻完。
 *
 * <p>这里钉五件事：
 * <ol>
 *   <li>没有差额时一个字都不许印（凭空的「可能还有更多」会让人去翻一个不存在的下一页）</li>
 *   <li>有差额时数字必须能对上：显示 N / 共 M / 另有 M−(offset+N)</li>
 *   <li>下一页 offset = 本页跳过的 + 本页实显的，与 SQL 的 LIMIT offset,size 同一算式（不重不漏的前提）</li>
 *   <li>不再出现「没有 offset」这种把人引向死胡同的旧文案</li>
 *   <li>不传 / 传负数 offset 都归一到 0 —— 老调用方的首页行为逐字不变</li>
 * </ol>
 */
class DispatchListTruncationTest {

    @Test
    @DisplayName("没差额不提示：看到的就是全部，不许让人去找下一页")
    void noGapMeansNoHint() {
        assertEquals("", ExpHubTools.dispatchMoreHint(3, 3L, 20, 0));
        assertEquals("", ExpHubTools.dispatchMoreHint(20, 12L, 20, 0), "总数比展示数还少（并发删除）时也不能印负数差额");
        assertEquals("", ExpHubTools.dispatchMoreHint(5, 25L, 10, 20), "offset 已翻到末页时也不能印下一页");
    }

    @Test
    @DisplayName("首页满 limit 时印真实差额，且三个数字互相对得上")
    void gapPrintsConsistentNumbers() {
        String hint = ExpHubTools.dispatchMoreHint(20, 57L, 20, 0);

        assertTrue(hint.contains("本次显示 20 张"), "没印显示条数：" + hint);
        assertTrue(hint.contains("共 57 张"), "没印真实总数：" + hint);
        assertTrue(hint.contains("另有 37 张未显示"), "差额算错（57-20=37）：" + hint);
        assertTrue(hint.contains("limit=20"), "没回显调用方传的 limit：" + hint);
        assertTrue(hint.contains("offset=0"), "没回显本页 offset：" + hint);
    }

    @Test
    @DisplayName("下一页 offset = 已跳过 + 本页实显，照抄就能接着翻")
    void nextOffsetMatchesSqlLimitArithmetic() {
        // 第 5 页：跳过 40、本页 10 条、库里 57 张 → 下一页 offset=50，剩 7 张
        String hint = ExpHubTools.dispatchMoreHint(10, 57L, 10, 40);

        assertTrue(hint.contains("offset=40"), "没回显本页 offset：" + hint);
        assertTrue(hint.contains("下一页传 offset=50"), "下一页 offset 算错（40+10=50）：" + hint);
        assertTrue(hint.contains("另有 7 张未显示"), "差额没扣掉已跳过的（57-40-10=7）：" + hint);
        assertTrue(hint.contains("limit 不变、排序不变"), "没说明照抄即可翻页：" + hint);
    }

    @Test
    @DisplayName("不许再说「没有 offset」/「调大 limit」这类死胡同文案")
    void hintMustNotSayNoOffsetAnymore() {
        String hint = ExpHubTools.dispatchMoreHint(50, 120L, 50, 0);

        assertFalse(hint.contains("没有 offset"), "翻页能力已上线，旧文案会把人引向死胡同：" + hint);
        assertFalse(hint.contains("调大 limit"), "不该再让人去调大 limit：" + hint);
        assertTrue(hint.contains("下一页传 offset=50"), "没给下一页参数：" + hint);
    }

    @Test
    @DisplayName("limit 小于总数时差额按实际显示数算，不是按 50 硬减")
    void gapUsesShownCountNotHardcodedLimit() {
        // 调用方传 limit=5、库里 9 张：差额是 4，不是 45
        String hint = ExpHubTools.dispatchMoreHint(5, 9L, 5, 0);
        assertTrue(hint.contains("另有 4 张未显示"), "差额没按实际展示条数算：" + hint);
    }

    @Test
    @DisplayName("offset 归一：不传 / 负数 = 首页，正数原样保留")
    void normalizeOffsetKeepsBackwardCompatibility() {
        assertEquals(0, ExpHubTools.normalizeDispatchOffset(null), "不传必须等于首页（改动前行为）");
        assertEquals(0, ExpHubTools.normalizeDispatchOffset(-5), "负数按 0 处理");
        assertEquals(0, ExpHubTools.normalizeDispatchOffset(0));
        assertEquals(50, ExpHubTools.normalizeDispatchOffset(50));
    }
}
