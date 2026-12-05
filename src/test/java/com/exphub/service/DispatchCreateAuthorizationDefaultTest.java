package com.exphub.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.exphub.entity.DispatchEvent;
import com.exphub.entity.DispatchHeader;
import com.exphub.mapper.DispatchEventMapper;
import com.exphub.mapper.DispatchHeaderMapper;
import com.exphub.mapper.DispatchItemMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 建单漏勾授权位的服务端硬拦（W-20261205-000007）：默认值翻转 + 组合校验。
 *
 * <p>为什么必须有这组测试：#3988 记了阁主 6 次漏勾，2026-12-05 第 7 次（九尾狐单只勾改代码、
 * 没勾数据写入，哨兵建不了线上实例，整单作废另开 W-20261205-000006）。靠人记就会复发，
 * 所以把规矩写进 DispatchService.create，且必须与 2.5.21 三处硬拦同源、不重复拦。
 *
 * <p>四条验收 + 三条反例：①全不传→默认放行；②只勾改代码→拒建；③只读声明→全 false；
 * ④四个正常勾→原样落库；⑤后台人工路径不变；⑥显式 false 不被翻转；⑦组合校验看显式值。
 */
class DispatchCreateAuthorizationDefaultTest {

    private DispatchService service;
    private DispatchHeaderMapper headerMapper;
    private DispatchEventMapper eventMapper;

    @BeforeEach
    void setUp() {
        service = new DispatchService();
        headerMapper = mock(DispatchHeaderMapper.class);
        eventMapper = mock(DispatchEventMapper.class);
        DispatchItemMapper itemMapper = mock(DispatchItemMapper.class);
        ReflectionTestUtils.setField(service, "headerMapper", headerMapper);
        ReflectionTestUtils.setField(service, "eventMapper", eventMapper);
        ReflectionTestUtils.setField(service, "itemMapper", itemMapper);
        when(headerMapper.selectOne(any(QueryWrapper.class))).thenReturn(null);
        when(headerMapper.selectCount(any(QueryWrapper.class))).thenReturn(0L);
        when(headerMapper.insert(any(DispatchHeader.class))).thenReturn(1);
    }

    /** 模拟 dispatch_create 把未勾选的可选参数以 null 全部塞进 map 的真实形态。 */
    private static Map<String, Boolean> allNullAuths() {
        Map<String, Boolean> m = new LinkedHashMap<>();
        for (String k : new String[]{"modifyCode", "commit", "push", "release", "dataWrite",
                "migration", "credential", "prodConfig", "securityGroup", "firewall", "spend"}) {
            m.put(k, null);
        }
        return m;
    }

    private DispatchHeader captureInserted() {
        org.mockito.ArgumentCaptor<DispatchHeader> cap =
                org.mockito.ArgumentCaptor.forClass(DispatchHeader.class);
        verify(headerMapper, times(1)).insert(cap.capture());
        return cap.getValue();
    }

    // ===== 验收 ① =====

    @Test
    @DisplayName("①-a 完全不传 auths（null）→ 落库 allowRelease=true 且 allowDataWrite=true")
    void noAuthsMapDefaultsBothTrue() {
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述：验证默认授权",
                3, null, null, "k", null);
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertTrue(Boolean.TRUE.equals(h.getAuthRelease()), "release 没默认翻转成 true");
        assertTrue(Boolean.TRUE.equals(h.getAuthDataWrite()), "dataWrite 没默认翻转成 true");
    }

    @Test
    @DisplayName("①-b 全 null map（dispatch_create 真实形态）→ 同样默认 true，且不会因没版本号被拒")
    void allNullMapDefaultsBothTrue() {
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述：验证默认授权",
                3, null, allNullAuths(), "k", null);
        assertTrue(out.ok(), "默认翻转不该触发发版版本号计算：" + out.message());
        DispatchHeader h = captureInserted();
        assertTrue(Boolean.TRUE.equals(h.getAuthRelease()));
        assertTrue(Boolean.TRUE.equals(h.getAuthDataWrite()));
    }

    // ===== 验收 ② =====

    @Test
    @DisplayName("② 只勾改代码、其余不传、不声明只读 → 拒建，文案点名缺失项与两条路，零写入")
    void codeOnlyWithoutReleaseOrDataWriteIsRejected() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("modifyCode", true);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述：要改服务端代码",
                3, null, auths, "k", null);
        assertFalse(out.ok(), "只勾改代码应拒建：" + out.message());
        assertTrue(out.message().contains("改代码"), out.message());
        assertTrue(out.message().contains("发版"), "没点名缺失的发版授权：" + out.message());
        assertTrue(out.message().contains("数据写入"), "没点名缺失的数据写入授权：" + out.message());
        assertTrue(out.message().contains("只读"), "没给只读这条出路：" + out.message());
        verify(headerMapper, never()).insert(any(DispatchHeader.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("②-b 显式 release=false + 勾 push → 仍拒建（组合校验看显式值，不看翻转后的落库值）")
    void explicitFalseReleaseStillRejectedWhenCodeAuth() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("push", true);
        auths.put("release", false);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述",
                3, null, auths, "k", null);
        assertFalse(out.ok(), out.message());
        verify(headerMapper, never()).insert(any(DispatchHeader.class));
    }

    // ===== 验收 ③ =====

    @Test
    @DisplayName("③-a 显式 allowReadOnly=true + 勾改代码 → 建单成功且所有授权位 false")
    void explicitReadOnlyForcesAllFalse() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("modifyCode", true);
        auths.put("readOnly", true);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "本单只读，核查线上配置",
                3, null, auths, "k", null);
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertFalse(Boolean.TRUE.equals(h.getAuthModifyCode()));
        assertFalse(Boolean.TRUE.equals(h.getAuthCommit()));
        assertFalse(Boolean.TRUE.equals(h.getAuthPush()));
        assertFalse(Boolean.TRUE.equals(h.getAuthRelease()));
        assertFalse(Boolean.TRUE.equals(h.getAuthDataWrite()));
        assertFalse(Boolean.TRUE.equals(h.getAuthMigration()));
        assertFalse(Boolean.TRUE.equals(h.getAuthCredential()));
        assertFalse(Boolean.TRUE.equals(h.getAuthProdConfig()));
        assertFalse(Boolean.TRUE.equals(h.getAuthSecurityGroup()));
        assertFalse(Boolean.TRUE.equals(h.getAuthFirewall()));
        assertFalse(Boolean.TRUE.equals(h.getAuthSpend()));
    }

    @Test
    @DisplayName("③-b 描述写「纯评估」声明 + 勾 push → 豁免组合校验，全 false")
    void descriptionReadOnlyPhraseAlsoWorks() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("push", true);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题",
                "【要做什么】纯评估：只读核对线上版本，不改任何文件",
                3, null, auths, "k", null);
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertFalse(Boolean.TRUE.equals(h.getAuthPush()));
        assertFalse(Boolean.TRUE.equals(h.getAuthRelease()));
        assertFalse(Boolean.TRUE.equals(h.getAuthDataWrite()));
    }

    // ===== 验收 ④ =====

    @Test
    @DisplayName("④ 四个授权位正常勾选 → 建单成功，显式值原样落库")
    void fourAuthsPassThrough() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("modifyCode", true);
        auths.put("commit", true);
        auths.put("push", true);
        auths.put("release", true);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述",
                3, null, auths, "k", "2.5.26");
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertTrue(Boolean.TRUE.equals(h.getAuthModifyCode()));
        assertTrue(Boolean.TRUE.equals(h.getAuthCommit()));
        assertTrue(Boolean.TRUE.equals(h.getAuthPush()));
        assertTrue(Boolean.TRUE.equals(h.getAuthRelease()));
        assertTrue(Boolean.TRUE.equals(h.getAuthDataWrite()), "没显式传的 dataWrite 走默认 true");
        assertEquals("2.5.26", h.getVersion());
    }

    // ===== 反例守卫 =====

    @Test
    @DisplayName("⑤ 后台人工建单路径既有行为不变：不传授权位仍是 false（不替越哥默认放开）")
    void humanPathKeepsOldBehavior() {
        DispatchService.Outcome out = service.create(
                "越哥", DispatchHeader.ORIGIN_HUMAN, "烛龙", "标题", "内容描述",
                3, null, allNullAuths(), null, null);
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertFalse(Boolean.TRUE.equals(h.getAuthRelease()));
        assertFalse(Boolean.TRUE.equals(h.getAuthDataWrite()));
    }

    @Test
    @DisplayName("⑥ 显式 false 不被翻转：确实不发版/不写数据的单显式传 false 后原样落库")
    void explicitFalseIsNotFlipped() {
        Map<String, Boolean> auths = allNullAuths();
        auths.put("release", false);
        auths.put("dataWrite", false);
        DispatchService.Outcome out = service.create(
                "阁主", DispatchHeader.ORIGIN_AI, "烛龙", "标题", "内容描述：只做文档",
                3, null, auths, "k", null);
        assertTrue(out.ok(), out.message());
        DispatchHeader h = captureInserted();
        assertFalse(Boolean.TRUE.equals(h.getAuthRelease()));
        assertFalse(Boolean.TRUE.equals(h.getAuthDataWrite()));
    }

    @Test
    @DisplayName("⑦ 纯函数：null/缺 key/显式 false 的判据；只读短语不误伤交卷话术")
    void pureFunctionBoundaries() {
        assertTrue(DispatchService.explicitOr(null, "release", true));
        assertTrue(DispatchService.explicitOr(Map.of(), "release", true));
        Map<String, Boolean> withNull = new LinkedHashMap<>();
        withNull.put("release", null);
        assertTrue(DispatchService.explicitOr(withNull, "release", true));
        assertFalse(DispatchService.explicitOr(Map.of("release", false), "release", true));
        assertTrue(DispatchService.explicitOr(Map.of("release", true), "release", false));

        assertFalse(DispatchService.isReadOnlyDeclaration(null, Map.of()));
        assertTrue(DispatchService.isReadOnlyDeclaration("本单只读核查", Map.of()));
        assertTrue(DispatchService.isReadOnlyDeclaration("纯文档改动", Map.of()));
        assertTrue(DispatchService.isReadOnlyDeclaration("纯评估", Map.of()));
        // 交卷话术「本轮只读核查」不是建单声明（不含完整短语）
        assertFalse(DispatchService.isReadOnlyDeclaration("本轮只读核查，未改动任何文档", Map.of()));
        assertTrue(DispatchService.isReadOnlyDeclaration("内容描述", Map.of("readOnly", true)));
    }
}
