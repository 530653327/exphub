package com.exphub.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.exphub.entity.DispatchEvent;
import com.exphub.entity.DispatchHeader;
import com.exphub.entity.DispatchItem;
import com.exphub.mapper.DispatchEventMapper;
import com.exphub.mapper.DispatchHeaderMapper;
import com.exphub.mapper.DispatchItemMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 授权位含发版 = 已授权，三处硬拦「还要二次确认」（W-20261123-000004）。
 *
 * <p><b>为什么必须有这组测试</b>：W-20261123-000003 授权位勾了改代码/commit/push/发版，
 * 越哥审核、验收都过了，但描述里一句「发版前必须越哥点头」让白泽停在部署前，
 * 线上还是 3.5.24 —— 同一件事批了两遍。授权位是「允许做」，没有任何代码保证
 * 「授权位存在 → 不得再设二次确认」，这里钉住三个口子：
 * ① 建单描述；② need_confirm 问发版；③ submit_accept 以 NEED 交卷。
 *
 * <p>另钉两条反例，防止「拦得过头」：
 * 建单描述里「发版前必须先跑 mvn clean test」是工程要求不许误伤；
 * 删除数据/生产配置/凭证/花钱四类在授权发版的单上仍可 need_confirm。
 */
class DispatchReleaseAuthorizationTest {

    private DispatchService service;
    private DispatchHeaderMapper headerMapper;
    private DispatchEventMapper eventMapper;
    private DispatchItemMapper itemMapper;

    private static DispatchHeader runningOrder(boolean authRelease) {
        DispatchHeader h = new DispatchHeader();
        h.setId(1L);
        h.setOrderNo("W-20261123-000099");
        h.setAssignee("烛龙");
        h.setCreator("阁主");
        h.setOrigin(DispatchHeader.ORIGIN_AI);
        h.setStatus(DispatchHeader.ST_RUNNING);
        h.setAuthRelease(authRelease);
        h.setApiKey("k");
        return h;
    }

    @BeforeEach
    void setUp() {
        service = new DispatchService();
        headerMapper = mock(DispatchHeaderMapper.class);
        eventMapper = mock(DispatchEventMapper.class);
        itemMapper = mock(DispatchItemMapper.class);
        ReflectionTestUtils.setField(service, "headerMapper", headerMapper);
        ReflectionTestUtils.setField(service, "itemMapper", itemMapper);
        ReflectionTestUtils.setField(service, "eventMapper", eventMapper);
        when(headerMapper.selectOne(any(QueryWrapper.class))).thenAnswer(inv -> runningOrder(true));
        when(headerMapper.update(any(), any(UpdateWrapper.class))).thenReturn(1);
        when(itemMapper.selectOne(any(QueryWrapper.class))).thenReturn(null);
    }

    // ===== ① 建单描述：命中软关卡拒建单，零写入 =====

    @Test
    @DisplayName("描述命中六类二次确认话术 → 拒建单，回显命中句，header/event 一行不写")
    void createRejectsReleaseGateSentence() {
        String[] gates = {
                "发版前必须越哥点头",
                "等越哥点头后再发",
                "等确认后发版",
                "发版需请示",
                "发版前先问一下",
                "确认后再部署"
        };
        for (String gate : gates) {
            String desc = "【要做什么】\n发布 3.5.25。\n" + gate + "。\n【验收】线上版本回读。";
            DispatchService.Outcome out = service.create(
                    "阁主", DispatchHeader.ORIGIN_AI, "白泽", "测试建单", desc,
                    1, 6L, Map.of("release", true), "k", "3.5.25");
            assertFalse(out.ok(), "应当拒建单：" + gate + " → " + out.message());
            assertTrue(out.message().contains(gate), "回执要点名命中句「" + gate + "」：" + out.message());
            assertTrue(out.message().contains("请删掉该句后重建"), out.message());
        }
        verify(headerMapper, never()).insert(any(DispatchHeader.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("反例：没勾发版的单，同样描述照常建（授权位没有发版就不是授权）")
    void createWithoutReleaseAuthIsNotBlocked() {
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "白泽", "测试建单",
                "发版前必须越哥点头。", 1, 6L, Map.of("release", false), "k", null);
        assertTrue(out.ok(), out.message());
        verify(headerMapper, times(1)).insert(any(DispatchHeader.class));
    }

    @Test
    @DisplayName("反例：「发版前必须先跑 mvn clean test 并确认 health UP」是工程要求，不许误伤")
    void createDoesNotBlockEngineeringPrerequisite() {
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "白泽", "测试建单",
                "发版前必须先跑 mvn clean test，确认 health UP 后再交卷。",
                1, 6L, Map.of("release", true), "k", "3.5.25");
        assertTrue(out.ok(), "工程前置条件被当成二次确认误伤了：" + out.message());
    }

    // ===== ② need_confirm：授权发版的单不许问发版，四类豁免 =====

    @Test
    @DisplayName("授权发版的单 need_confirm 问「要不要发版/部署」→ 拒，header/item/event 一行不动")
    void needConfirmRejectsReleaseQuestionWhenAuthorized() {
        String[][] qa = {
                {"要不要现在发版？", "建议直接发"},
                {"部署前还需要你确认吗", "我等你点头"},
                {"线上要不要上线", "建议先上"},
                {"deploy now?", "yes, release it"}
        };
        for (String[] pair : qa) {
            DispatchService.Outcome out = service.needConfirm(
                    "W-20261123-000099", "烛龙", pair[0], pair[1], "k");
            assertFalse(out.ok(), "应当拒收：" + pair[0] + " → " + out.message());
            assertTrue(out.message().contains("已授权发版"), out.message());
            assertTrue(out.message().contains("请直接执行部署后交卷"), out.message());
        }
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(itemMapper, never()).insert(any(DispatchItem.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("没勾发版的单问发版 → 照常允许（这不是授权位能管的事）")
    void needConfirmAllowsReleaseQuestionWithoutAuth() {
        when(headerMapper.selectOne(any(QueryWrapper.class))).thenAnswer(inv -> runningOrder(false));
        DispatchService.Outcome out = service.needConfirm(
                "W-20261123-000099", "烛龙", "要不要现在发版？", "建议直接发", "k");
        assertTrue(out.ok(), out.message());
    }

    @Test
    @DisplayName("四类必问在授权发版的单上仍可 need_confirm（删除数据/生产配置/凭证/花钱）")
    void mandatoryConfirmTopicsStillAllowed() {
        String[][] qa = {
                {"部署前是否先删除生产数据？", "建议先备份，再删旧表数据"},
                {"发版需要改生产配置，改哪一项？", "建议只改连接池大小"},
                {"部署要用凭证，给我哪一把？", "建议用只读那把"},
                {"上线要买证书，花这笔钱吗？", "建议先买一年"}
        };
        for (String[] pair : qa) {
            DispatchService.Outcome out = service.needConfirm(
                    "W-20261123-000099", "烛龙", pair[0], pair[1], "k");
            assertTrue(out.ok(), "四类必问被误拦了：" + pair[0] + " → " + out.message());
        }
    }

    // ===== ③ submit_accept：授权发版的单不许以 NEED 交卷 =====

    @Test
    @DisplayName("授权发版的单 submit_accept(targetFlag=NEED) → 拒，header/item/event 一行不动")
    void submitAcceptRejectsNeedWhenAuthorized() {
        DispatchService.Outcome out = service.submitAccept(
                "W-20261123-000099", "烛龙", "代码改完了", "文档回填：无 —— 本轮只读核查，未改动任何文档",
                "NEED", "目标 3.5.25，先 mvn clean test 再 deploy", "k");
        assertFalse(out.ok(), out.message());
        assertTrue(out.message().contains("不许以「需发版」交卷"), out.message());
        assertTrue(out.message().contains("数据未改动"), out.message());
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(itemMapper, never()).insert(any(DispatchItem.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("授权发版的单 RELEASED（带齐证据）/ NONE（带理由）照常收")
    void submitAcceptAllowsReleasedAndNoneWhenAuthorized() {
        DispatchService.Outcome released = service.submitAccept(
                "W-20261123-000099", "烛龙", "已发版", "文档回填：无 —— 本轮只读核查，未改动任何文档",
                "RELEASED", "commit 387cf14 / 线上 ping 回读 3.5.25 / health UP", "k");
        assertTrue(released.ok(), released.message());

        DispatchService.Outcome none = service.submitAccept(
                "W-20261123-000099", "烛龙", "纯文档", "文档回填：无 —— 本轮只读核查，未改动任何文档",
                "NONE", "纯文档改动，无版本号", "k");
        assertTrue(none.ok(), none.message());
    }

    @Test
    @DisplayName("没勾发版的单保持三选一：NEED 照常收（不改变旧语义）")
    void submitAcceptNeedStillAllowedWithoutAuth() {
        when(headerMapper.selectOne(any(QueryWrapper.class))).thenAnswer(inv -> runningOrder(false));
        DispatchService.Outcome out = service.submitAccept(
                "W-20261123-000099", "烛龙", "待发版", "文档回填：无 —— 本轮只读核查，未改动任何文档",
                "NEED", "目标 3.5.25，先 mvn clean test 再 deploy", "k");
        assertTrue(out.ok(), out.message());
    }

    // ===== 纯函数边界 =====

    @Test
    @DisplayName("描述扫描按句切分并回显命中句；空描述不炸；跨行也能找到")
    void gateScannerBoundaries() {
        assertNull(DispatchService.releaseGateInDescription(null));
        assertNull(DispatchService.releaseGateInDescription("  "));
        assertNull(DispatchService.releaseGateInDescription("改完自行部署，不等指令。"));
        assertEquals("发版需请示",
                DispatchService.releaseGateInDescription("第一段。\n发版需请示。\n第三段。"));
    }

    @Test
    @DisplayName("need_confirm 纯函数：未授权一律放行；授权但无发版意图放行")
    void needConfirmPureBoundaries() {
        assertNull(DispatchService.releaseNeedConfirmViolation(false, "要不要发版", "建议发"));
        assertNull(DispatchService.releaseNeedConfirmViolation(true, "文档放哪", "建议放 docs/"));
        assertNotNull(DispatchService.releaseNeedConfirmViolation(true, "要不要发版", "建议发"));
    }
}
