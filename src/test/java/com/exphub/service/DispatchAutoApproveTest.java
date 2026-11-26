package com.exphub.service;

import com.exphub.entity.DispatchEvent;
import com.exphub.entity.DispatchHeader;
import com.exphub.entity.DispatchSetting;
import com.exphub.mapper.DispatchEventMapper;
import com.exphub.mapper.DispatchHeaderMapper;
import com.exphub.mapper.DispatchSettingMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自动审核开关（W-20261126-000003）的守卫。
 *
 * <p><b>为什么必须盯住「写进库的状态」而不是「create 返回 ok」</b>：
 * 开关打开后如果状态还是 REVIEWING，单子会永远挂在待审核无人接 —— 全链路不报错，
 * 只有哨兵那边「没有符合条件的单」。所以断言必须看 header.status / reviewer / 事件类型。
 *
 * <p>关闭时行为必须与改动前完全一致（落 REVIEWING、不记 REVIEW_PASS），防止新开关误伤老流程。
 */
@ExtendWith(MockitoExtension.class)
class DispatchAutoApproveTest {

    @Mock
    private DispatchHeaderMapper headerMapper;
    @Mock
    private DispatchEventMapper eventMapper;
    @Mock
    private DispatchSettingMapper settingMapper;
    @InjectMocks
    private DispatchService dispatchService;

    private static DispatchSetting setting(String value) {
        DispatchSetting s = new DispatchSetting();
        s.setSettingKey(DispatchService.SETTING_AUTO_APPROVE);
        s.setSettingValue(value);
        return s;
    }

    private DispatchHeader createAndCapture() {
        DispatchService.Outcome out = dispatchService.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "自动审核测试", "测试内容", 3, null,
                Map.of(), "test-api-key", null);
        assertTrue(out.ok(), "建单不应失败：" + out.message());
        ArgumentCaptor<DispatchHeader> cap = ArgumentCaptor.forClass(DispatchHeader.class);
        verify(headerMapper).insert(cap.capture());
        return cap.getValue();
    }

    @Test
    @DisplayName("开关关闭：建单落 REVIEWING，审核人不回填，不记 REVIEW_PASS —— 老流程一字未动")
    void offKeepsReviewing() {
        when(settingMapper.selectById(DispatchService.SETTING_AUTO_APPROVE)).thenReturn(setting("0"));

        DispatchHeader h = createAndCapture();

        assertEquals(DispatchHeader.ST_REVIEWING, h.getStatus());
        assertNull(h.getReviewer(), "没开自动审核却填了审核人，审计链造假");
        ArgumentCaptor<DispatchEvent> ec = ArgumentCaptor.forClass(DispatchEvent.class);
        verify(eventMapper, atLeastOnce()).insert(ec.capture());
        assertTrue(ec.getAllValues().stream().noneMatch(e -> DispatchEvent.EV_REVIEW_PASS.equals(e.getEventType())),
                "没开自动审核却记了审核通过事件");
    }

    @Test
    @DisplayName("开关开启：建单直接落 READY，审核人标「自动审核」，事件记 CREATE + REVIEW_PASS(SYSTEM)")
    void onGoesStraightToReady() {
        when(settingMapper.selectById(DispatchService.SETTING_AUTO_APPROVE)).thenReturn(setting("1"));

        DispatchHeader h = createAndCapture();

        assertEquals(DispatchHeader.ST_READY, h.getStatus(), "开关开了还落 REVIEWING，单子会永远挂在待审核");
        assertEquals(DispatchService.AUTO_REVIEWER, h.getReviewer());
        assertNotNull(h.getReviewedAt());
        ArgumentCaptor<DispatchEvent> ec = ArgumentCaptor.forClass(DispatchEvent.class);
        verify(eventMapper, times(2)).insert(ec.capture());
        List<DispatchEvent> evs = ec.getAllValues();
        assertEquals(DispatchEvent.EV_CREATE, evs.get(0).getEventType());
        assertEquals(DispatchEvent.EV_REVIEW_PASS, evs.get(1).getEventType());
        assertEquals(DispatchEvent.ACTOR_SYSTEM, evs.get(1).getActorType(),
                "自动审核既不是越哥本人点、也不是 AI 助手，必须单列 SYSTEM");
    }

    @Test
    @DisplayName("设置行缺失（升级空窗/单测无 mapper）→ 默认关闭，绝不把未知当成开启")
    void missingSettingDefaultsToOff() {
        when(settingMapper.selectById(DispatchService.SETTING_AUTO_APPROVE)).thenReturn(null);

        assertFalse(dispatchService.isAutoApprove());
        assertEquals(DispatchHeader.ST_REVIEWING, createAndCapture().getStatus());
    }

    @Test
    @DisplayName("切换开关写入 setting_value，回执明说开/关；行不存在时插入而不是静默失败")
    void toggleWritesValueAndReports() {
        when(settingMapper.update(any(), any())).thenReturn(0);

        DispatchService.Outcome on = dispatchService.setAutoApprove(true);

        assertTrue(on.ok());
        ArgumentCaptor<DispatchSetting> cap = ArgumentCaptor.forClass(DispatchSetting.class);
        verify(settingMapper).insert(cap.capture());
        assertEquals("1", cap.getValue().getSettingValue());
        assertTrue(on.message().contains("已开启"), "回执没说清开关状态：" + on.message());
    }
}
