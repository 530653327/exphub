package com.exphub.service;

import com.exphub.entity.ExpUsageLog;
import com.exphub.mapper.ExpUsageLogMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 经验使用埋点行为测试（派单 W-20261209-000024）。
 *
 * <p>覆盖「读代码看不出来、只能实测」的行为：HIT 只记前 10 条 + 排名位次、
 * 写入异常一律吞掉不影响返回、query 截断、窗口白名单、转化率分母为 0。
 * 不连库、不起 Spring 上下文，纯 Mockito（符合项目测试约定）。
 */
class ExpUsageServiceTest {

    private ExpUsageService serviceWith(ExpUsageLogMapper mapper) {
        ExpUsageService s = new ExpUsageService();
        ReflectionTestUtils.setField(s, "logMapper", mapper);
        return s;
    }

    @Test
    void hitRecordsOnlyTopTenWithRank() {
        ExpUsageLogMapper mapper = mock(ExpUsageLogMapper.class);
        ExpUsageService s = serviceWith(mapper);

        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 25; i++) ids.add(i);
        // firstRank=3：模拟 offset=2 的翻页，排名应从 3 开始
        s.recordHit("batch-001", ids, 3, "部署 踩坑");

        ArgumentCaptor<ExpUsageLog> cap = ArgumentCaptor.forClass(ExpUsageLog.class);
        verify(mapper, times(ExpUsageService.HIT_TOP_N)).insert(cap.capture());
        List<ExpUsageLog> rows = cap.getAllValues();
        assertEquals(10, rows.size(), "只记前 10 条，第 11 名以后不灌库");
        assertEquals("HIT", rows.get(0).getEventType());
        assertEquals(1L, rows.get(0).getDocId());
        assertEquals(3, rows.get(0).getRankNo(), "firstRank=3 时首条排名=3");
        assertEquals(10L, rows.get(9).getDocId());
        assertEquals(12, rows.get(9).getRankNo(), "第 10 条排名 = 3+9 = 12");
        assertEquals("batch-001", rows.get(0).getBatchId());
        assertEquals("部署 踩坑", rows.get(0).getQueryText());
    }

    @Test
    void hitWithEmptyListWritesNothing() {
        ExpUsageLogMapper mapper = mock(ExpUsageLogMapper.class);
        ExpUsageService s = serviceWith(mapper);
        s.recordHit("b", List.of(), 1, "x");
        verify(mapper, never()).insert(any(ExpUsageLog.class));
    }

    @Test
    void queryIsTruncatedToColumnWidth() {
        ExpUsageLogMapper mapper = mock(ExpUsageLogMapper.class);
        ExpUsageService s = serviceWith(mapper);
        String longQuery = "词".repeat(500);
        s.recordHit("b", List.of(1L), 1, longQuery);
        ArgumentCaptor<ExpUsageLog> cap = ArgumentCaptor.forClass(ExpUsageLog.class);
        verify(mapper).insert(cap.capture());
        assertTrue(cap.getValue().getQueryText().length() <= 200, "query 截断到 200 字");
        assertTrue(cap.getValue().getQueryText().contains("截断"));
    }

    @Test
    void insertFailureIsSwallowed() {
        ExpUsageLogMapper mapper = mock(ExpUsageLogMapper.class);
        doThrow(new RuntimeException("table full")).when(mapper).insert(any(ExpUsageLog.class));
        ExpUsageService s = serviceWith(mapper);
        // 三条埋点都不能往外抛异常 —— 这是「绝不影响工具返回」的核心保证
        assertDoesNotThrow(() -> s.recordHit("b", List.of(1L, 2L), 1, "q"));
        assertDoesNotThrow(() -> s.recordRead(1L));
        assertDoesNotThrow(() -> s.recordFeedback(1L, true));
    }

    @Test
    void readAndFeedbackCarryHelpful() {
        ExpUsageLogMapper mapper = mock(ExpUsageLogMapper.class);
        ExpUsageService s = serviceWith(mapper);
        s.recordRead(42L);
        s.recordFeedback(42L, false);
        ArgumentCaptor<ExpUsageLog> cap = ArgumentCaptor.forClass(ExpUsageLog.class);
        verify(mapper, times(2)).insert(cap.capture());
        assertEquals("READ", cap.getAllValues().get(0).getEventType());
        assertEquals(42L, cap.getAllValues().get(0).getDocId());
        assertEquals("FEEDBACK", cap.getAllValues().get(1).getEventType());
        assertEquals(0, cap.getAllValues().get(1).getHelpful(), "helpful=false 记 0");
    }

    @Test
    void windowWhitelistOnlySevenThirtyNinety() {
        assertEquals(7, ExpUsageService.normalizeWindow(7));
        assertEquals(30, ExpUsageService.normalizeWindow(30));
        assertEquals(90, ExpUsageService.normalizeWindow(90));
        assertEquals(30, ExpUsageService.normalizeWindow(0));
        assertEquals(30, ExpUsageService.normalizeWindow(-1));
        assertEquals(30, ExpUsageService.normalizeWindow(15));
        assertEquals(30, ExpUsageService.normalizeWindow(365));
    }

    @Test
    void conversionRateHandlesZeroDenominator() {
        assertNull(ExpUsageService.conversionRate(0L, 5L), "没被搜出过（直读）时无转化率，显示 —");
        assertEquals(50.0, ExpUsageService.conversionRate(10L, 5L));
        assertEquals(100.0, ExpUsageService.conversionRate(2L, 2L));
    }
}
