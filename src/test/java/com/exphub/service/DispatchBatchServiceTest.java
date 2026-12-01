package com.exphub.service;

import com.exphub.entity.DispatchHeader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 后台派单批量动作守卫（W-20261128-000018）。
 *
 * <p>盯住四件事：
 * ① 参数层不合格（空选 / 未知动作 / 取消或驳回缺原因 / 超上限）时**一张都不执行**；
 * ② 部分成功要把成功和跳过分开报，跳过必须带单条给出的原因；
 * ③ 一张抛异常不影响后面的单（逐单独立事务的前提是循环不中断）；
 * ④ 重复单号只执行一次，否则第二次必然失败并污染回执。
 */
@ExtendWith(MockitoExtension.class)
class DispatchBatchServiceTest {

    @Mock
    private DispatchService dispatchService;

    @InjectMocks
    private DispatchBatchService batchService;

    private static DispatchService.Outcome ok(String msg) {
        return DispatchService.Outcome.success(msg, null, null);
    }

    private static DispatchService.Outcome fail(String msg) {
        return DispatchService.Outcome.fail(msg);
    }

    @Test
    @DisplayName("空选：直接拒绝，一张都不执行")
    void emptySelectionIsRejected() {
        DispatchBatchService.BatchResult r = batchService.run("APPROVE", List.of(), null);

        assertFalse(r.accepted());
        assertEquals(0, r.success());
        assertTrue(r.receipt().contains("没有勾选任何单"), r.receipt());
        verifyNoInteractions(dispatchService);
    }

    @Test
    @DisplayName("空白单号不算选中：null / 空白 / 超长串都被清掉")
    void blankOrderNosAreDropped() {
        List<String> raw = new ArrayList<>();
        raw.add(null);
        raw.add("   ");
        raw.add("x".repeat(41));
        DispatchBatchService.BatchResult r = batchService.run("APPROVE", raw, null);

        assertFalse(r.accepted());
        verifyNoInteractions(dispatchService);
    }

    @Test
    @DisplayName("未知动作：拒绝并列出可用动作，不做默认兜底")
    void unknownActionIsRejected() {
        DispatchBatchService.BatchResult r = batchService.run("SET_STATUS", List.of("W-20260101-000001"), null);

        assertFalse(r.accepted());
        assertTrue(r.receipt().contains("未知动作"), r.receipt());
        assertTrue(r.receipt().contains("审核通过"), "回执要告诉调用方到底支持哪些动作：" + r.receipt());
        verifyNoInteractions(dispatchService);
    }

    @Test
    @DisplayName("批量取消没填原因：拒绝，不拿「人工取消」之类的默认值顶上")
    void cancelRequiresReason() {
        DispatchBatchService.BatchResult r = batchService.run("CANCEL", List.of("W-20260101-000001"), "   ");

        assertFalse(r.accepted());
        assertTrue(r.receipt().contains("必须填写统一原因"), r.receipt());
        verify(dispatchService, never()).cancel(anyString(), any());
    }

    @Test
    @DisplayName("批量验收驳回没填理由：拒绝")
    void verifyRejectRequiresReason() {
        DispatchBatchService.BatchResult r =
                batchService.run("VERIFY_REJECT", List.of("W-20260101-000001"), null);

        assertFalse(r.accepted());
        assertTrue(r.receipt().contains("必须填写统一理由"), r.receipt());
        verify(dispatchService, never()).verifyReject(anyString(), any());
    }

    @Test
    @DisplayName("部分成功：状态不匹配的进「跳过」，回执带每单原因")
    void partialSuccessReportsSkipsWithReasons() {
        when(dispatchService.approve(eq("W-20260101-000001"), isNull()))
                .thenReturn(ok("已审核通过，单子进入「待接单」，哨兵可以接了。"));
        when(dispatchService.approve(eq("W-20260101-000002"), isNull()))
                .thenReturn(fail("当前状态是「进行中」，只有「待审核」能审。"));

        DispatchBatchService.BatchResult r = batchService.run("APPROVE",
                List.of("W-20260101-000001", "W-20260101-000002"), null);

        assertTrue(r.accepted());
        assertEquals(1, r.success());
        assertEquals(1, r.skipped());
        String receipt = r.receipt();
        assertTrue(receipt.contains("✔ W-20260101-000001"), receipt);
        assertTrue(receipt.contains("⏭ W-20260101-000002"), receipt);
        assertTrue(receipt.contains("只有「待审核」能审"), "跳过原因被吞了：" + receipt);
    }

    @Test
    @DisplayName("一张抛异常：记成跳过并继续处理后续单（逐单事务不是整批回滚）")
    void exceptionOnOneOrderDoesNotStopTheBatch() {
        when(dispatchService.approve(eq("W-20260101-000001"), isNull()))
                .thenThrow(new IllegalStateException("db down"));
        when(dispatchService.approve(eq("W-20260101-000002"), isNull()))
                .thenReturn(ok("已审核通过"));

        DispatchBatchService.BatchResult r = batchService.run("APPROVE",
                List.of("W-20260101-000001", "W-20260101-000002"), null);

        assertEquals(2, r.items().size());
        assertEquals(1, r.success());
        assertEquals(1, r.skipped());
        assertTrue(r.receipt().contains("执行异常"), r.receipt());
        assertTrue(r.receipt().contains("✔ W-20260101-000002"), "后一张没有被执行：" + r.receipt());
    }

    @Test
    @DisplayName("全部跳过：回执必须写「0 单成功」，不能只有一句模糊的完成")
    void allSkippedSaysZeroSuccess() {
        when(dispatchService.verifyPass(anyString(), any()))
                .thenReturn(fail("当前状态是「进行中」，只有「待验收」能验。"));

        DispatchBatchService.BatchResult r =
                batchService.run("VERIFY_PASS", List.of("W-20260101-000001"), null);

        assertEquals(0, r.success());
        assertEquals(1, r.skipped());
        assertTrue(r.receipt().contains("0 单成功"), r.receipt());
        assertTrue(r.receipt().contains("没有任何一张被修改"), r.receipt());
    }

    @Test
    @DisplayName("重复单号只执行一次（同一单点两次动作，第二次必然失败）")
    void duplicateOrderNosRunOnce() {
        when(dispatchService.approve(eq("W-20260101-000001"), isNull())).thenReturn(ok("已审核通过"));

        DispatchBatchService.BatchResult r = batchService.run("APPROVE",
                List.of("W-20260101-000001", "W-20260101-000001", "  W-20260101-000001  "), null);

        assertEquals(1, r.items().size());
        verify(dispatchService).approve(eq("W-20260101-000001"), isNull());
    }

    @Test
    @DisplayName("闭环单（DONE/CANCELLED）在服务端被过滤：即使前端漏网也不进入批量动作")
    void closedOrdersAreFilteredBeforeAction() {
        DispatchHeader done = new DispatchHeader();
        done.setStatus(DispatchHeader.ST_DONE);
        DispatchHeader cancelled = new DispatchHeader();
        cancelled.setStatus(DispatchHeader.ST_CANCELLED);
        when(dispatchService.get("W-20260101-000001")).thenReturn(done);
        when(dispatchService.get("W-20260101-000002")).thenReturn(cancelled);

        DispatchBatchService.BatchResult r = batchService.run("APPROVE",
                List.of("W-20260101-000001", "W-20260101-000002"), null);

        assertTrue(r.accepted());
        assertEquals(0, r.success());
        assertEquals(2, r.skipped());
        assertTrue(r.receipt().contains("闭环"), r.receipt());
        assertTrue(r.receipt().contains("已过滤"), r.receipt());
        verify(dispatchService, never()).approve(anyString(), any());
    }

    @Test
    @DisplayName("闭环单被过滤的同时，可操作的单照常执行（不误伤正常单）")
    void closedFilterDoesNotBlockLiveOrders() {
        DispatchHeader done = new DispatchHeader();
        done.setStatus(DispatchHeader.ST_DONE);
        when(dispatchService.get("W-20260101-000001")).thenReturn(done);
        when(dispatchService.approve(eq("W-20260101-000002"), isNull())).thenReturn(ok("已审核通过"));

        DispatchBatchService.BatchResult r = batchService.run("APPROVE",
                List.of("W-20260101-000001", "W-20260101-000002"), null);

        assertEquals(1, r.success());
        assertEquals(1, r.skipped());
        verify(dispatchService, never()).approve(eq("W-20260101-000001"), any());
        verify(dispatchService).approve(eq("W-20260101-000002"), isNull());
    }

    @Test
    @DisplayName("驳回：统一理由原样传给每一张单")
    void verifyRejectPassesSharedReason() {
        when(dispatchService.verifyReject(eq("W-20260101-000001"), eq("横屏跑不起来")))
                .thenReturn(ok("已驳回"));
        when(dispatchService.verifyReject(eq("W-20260101-000002"), eq("横屏跑不起来")))
                .thenReturn(ok("已驳回"));

        DispatchBatchService.BatchResult r = batchService.run("VERIFY_REJECT",
                List.of("W-20260101-000001", "W-20260101-000002"), "  横屏跑不起来  ");

        assertEquals(2, r.success());
        verify(dispatchService).verifyReject("W-20260101-000001", "横屏跑不起来");
        verify(dispatchService).verifyReject("W-20260101-000002", "横屏跑不起来");
    }

    @Test
    @DisplayName("超过单批上限：拒绝并说明收到多少单，不悄悄截断")
    void tooManyOrdersAreRejected() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < DispatchBatchService.MAX_BATCH + 1; i++) {
            many.add("W-20260101-" + String.format("%06d", i));
        }
        DispatchBatchService.BatchResult r = batchService.run("APPROVE", many, null);

        assertFalse(r.accepted());
        assertTrue(r.receipt().contains("一次最多 " + DispatchBatchService.MAX_BATCH + " 单"), r.receipt());
        assertTrue(r.receipt().contains("本次收到 " + (DispatchBatchService.MAX_BATCH + 1) + " 单"), r.receipt());
        verifyNoInteractions(dispatchService);
    }

    @Test
    @DisplayName("回跳地址只认后台派单页两个前缀，其余一律回默认页（防开放重定向）")
    void returnToIsWhitelisted() {
        assertEquals("/dispatch?status=REVIEWING&page=2",
                DispatchBatchService.safeReturnTo("/dispatch?status=REVIEWING&page=2", "/dispatch"));
        assertEquals("/m/dispatch?page=2",
                DispatchBatchService.safeReturnTo("/m/dispatch?page=2", "/m/dispatch"));
        assertEquals("/dispatch", DispatchBatchService.safeReturnTo("https://evil.example/x", "/dispatch"));
        assertEquals("/dispatch", DispatchBatchService.safeReturnTo("//evil.example/x", "/dispatch"));
        assertEquals("/dispatch", DispatchBatchService.safeReturnTo("/dispatch/../etc/passwd", "/dispatch"));
        assertEquals("/m/dispatch", DispatchBatchService.safeReturnTo(null, "/m/dispatch"));
    }
}
