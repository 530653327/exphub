package com.exphub.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.exphub.entity.DispatchEvent;
import com.exphub.entity.DispatchHeader;
import com.exphub.entity.DispatchItem;
import com.exphub.entity.Doc;
import com.exphub.mapper.DispatchEventMapper;
import com.exphub.mapper.DispatchHeaderMapper;
import com.exphub.mapper.DispatchItemMapper;
import com.exphub.mapper.DocMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * 文档回填硬拦守卫（W-20261126-000004 / 2.5.23）：submit_accept 交卷正文必须申报
 * 「文档回填：...」，服务端核对文档验证时间晚于本单接单时间，缺项/核对不过零写入。
 * 参照 DispatchSourceReleaseTest 的「拒收路径 verify never」写法。
 */
class DispatchDocBackfillTest {

    private static final LocalDateTime ACCEPTED = LocalDateTime.of(2026, 11, 26, 10, 0, 0);
    private static final String ORDER = "W-20261126-000099";
    private static final String CONCL = "做完了";
    private static final String NONE_EVIDENCE = "纯文档改动，无版本号";
    private static final String NO_DECL = "本轮只读核查，未改动任何文档";

    private DispatchService service;
    private DispatchHeaderMapper headerMapper;
    private DispatchEventMapper eventMapper;
    private DispatchItemMapper itemMapper;
    private DocMapper docMapper;

    private DispatchHeader runningOrder() {
        DispatchHeader h = new DispatchHeader();
        h.setId(1L);
        h.setOrderNo(ORDER);
        h.setAssignee("烛龙");
        h.setCreator("阁主");
        h.setOrigin(DispatchHeader.ORIGIN_AI);
        h.setStatus(DispatchHeader.ST_RUNNING);
        h.setAcceptedAt(ACCEPTED);
        h.setApiKey("k");
        return h;
    }

    private static Doc doc(long id, String title, LocalDateTime verified) {
        Doc d = new Doc();
        d.setId(id);
        d.setTitle(title);
        d.setLastVerifiedAt(verified);
        return d;
    }

    @BeforeEach
    void setUp() {
        service = new DispatchService();
        headerMapper = mock(DispatchHeaderMapper.class);
        eventMapper = mock(DispatchEventMapper.class);
        itemMapper = mock(DispatchItemMapper.class);
        docMapper = mock(DocMapper.class);
        ReflectionTestUtils.setField(service, "headerMapper", headerMapper);
        ReflectionTestUtils.setField(service, "itemMapper", itemMapper);
        ReflectionTestUtils.setField(service, "eventMapper", eventMapper);
        ReflectionTestUtils.setField(service, "docMapper", docMapper);
        when(headerMapper.selectOne(any(QueryWrapper.class))).thenAnswer(inv -> runningOrder());
        when(headerMapper.update(any(), any(UpdateWrapper.class))).thenReturn(1);
        when(itemMapper.selectOne(any(QueryWrapper.class))).thenReturn(null);
    }

    // ===== ① 纯函数：申报格式解析 =====

    @Test
    @DisplayName("ID 申报：# 前缀 + 中英文逗号 + 空格，都解析成 ID 列表")
    void parseIds() {
        DispatchService.DocBackfillDecl d = DispatchService.parseDocBackfill(
                "详细过程第一行\n文档回填：#3526,#3554\n结尾");
        assertNotNull(d);
        assertFalse(d.none());
        assertNull(d.error());
        assertEquals(List.of(3526L, 3554L), d.docIds());

        DispatchService.DocBackfillDecl d2 = DispatchService.parseDocBackfill("文档回填: 3526， 3554 3600");
        assertEquals(List.of(3526L, 3554L, 3600L), d2.docIds());
    }

    @Test
    @DisplayName("「无 —— 理由」解析成 none；理由 ≥4 字")
    void parseNone() {
        DispatchService.DocBackfillDecl d =
                DispatchService.parseDocBackfill("文档回填：无 —— 本轮只读核查，未改动任何文档");
        assertTrue(d.none());
        assertNull(d.error());
        assertTrue(d.reason().contains("只读核查"));
    }

    @Test
    @DisplayName("没有申报行返回 null；「无」理由不足 / ID 解析不出带 error")
    void parseBad() {
        assertNull(DispatchService.parseDocBackfill(null));
        assertNull(DispatchService.parseDocBackfill(""));
        assertNull(DispatchService.parseDocBackfill("这次改了文档 #3526，见正文"), "宽匹配不算申报");

        DispatchService.DocBackfillDecl shortReason = DispatchService.parseDocBackfill("文档回填：无 —— 短");
        assertNotNull(shortReason.error());
        assertTrue(shortReason.error().contains("≥4 字"));

        DispatchService.DocBackfillDecl garbage = DispatchService.parseDocBackfill("文档回填：随便写写");
        assertNotNull(garbage.error());
        assertTrue(garbage.error().contains("解析不出"));
    }

    // ===== ② 端到端：缺项零写入 =====

    @Test
    @DisplayName("交卷正文无「文档回填：」→ 拒收，header/item/event 一行不动")
    void missingDeclarationZeroWrite() {
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "详细过程",
                "NONE", NONE_EVIDENCE, "k");
        assertFalse(out.ok(), out.message());
        assertTrue(out.message().contains("缺少文档回填申报"), out.message());
        assertTrue(out.message().contains("已拒收，数据未改动"), out.message());
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(itemMapper, never()).insert(any(DispatchItem.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("ID 解析不出 → 拒收，零写入")
    void badIdZeroWrite() {
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "文档回填：随便写写",
                "NONE", NONE_EVIDENCE, "k");
        assertFalse(out.ok());
        assertTrue(out.message().contains("解析不出"), out.message());
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("写「无」但理由不足 → 拒收，零写入")
    void shortReasonZeroWrite() {
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "文档回填：无 —— 短",
                "NONE", NONE_EVIDENCE, "k");
        assertFalse(out.ok());
        assertTrue(out.message().contains("≥4 字"), out.message());
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    // ===== ③ 服务端核对验证时间 =====

    @Test
    @DisplayName("文档验证时间早于接单时间 → 拒收，逐条列出 ID/标题/验证时间/接单时间，零写入")
    void verifiedBeforeAcceptedZeroWrite() {
        when(docMapper.selectById(3526L)).thenReturn(doc(3526, "旧版对接文档", ACCEPTED.minusDays(1)));
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "文档回填：#3526",
                "NONE", NONE_EVIDENCE, "k");
        assertFalse(out.ok(), out.message());
        String m = out.message();
        assertTrue(m.contains("#3526"), m);
        assertTrue(m.contains("旧版对接文档"), m);
        assertTrue(m.contains("2026-11-25"), "列出该文档当前验证时间：" + m);
        assertTrue(m.contains("2026-11-26"), "列出本单接单时间：" + m);
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(itemMapper, never()).insert(any(DispatchItem.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("文档 ID 不存在 → 拒收并点名 ID，零写入")
    void missingDocZeroWrite() {
        when(docMapper.selectById(9999L)).thenReturn(null);
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "文档回填：#9999",
                "NONE", NONE_EVIDENCE, "k");
        assertFalse(out.ok(), out.message());
        assertTrue(out.message().contains("#9999"), out.message());
        assertTrue(out.message().contains("查不到"), out.message());
        verify(headerMapper, never()).update(any(), any(UpdateWrapper.class));
        verify(eventMapper, never()).insert(any(DispatchEvent.class));
    }

    @Test
    @DisplayName("合法 ID 申报（验证时间晚于接单）→ 通过，落 DOC_BACKFILL 事件含申报原文")
    void legalIdsPass() {
        when(docMapper.selectById(3526L)).thenReturn(doc(3526, "新版对接文档", ACCEPTED.plusMinutes(5)));
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, "文档回填：#3526",
                "NONE", NONE_EVIDENCE, "k");
        assertTrue(out.ok(), out.message());

        ArgumentCaptor<DispatchEvent> ec = ArgumentCaptor.forClass(DispatchEvent.class);
        verify(eventMapper, times(3)).insert(ec.capture());
        DispatchEvent backfill = ec.getAllValues().stream()
                .filter(e -> DispatchEvent.EV_DOC_BACKFILL.equals(e.getEventType())).findFirst().orElseThrow();
        assertEquals("文档回填：#3526", backfill.getEvidence());
        assertEquals("烛龙", backfill.getActor());
        assertEquals(DispatchEvent.ACTOR_AI, backfill.getActorType());
        assertEquals(DispatchHeader.ST_VERIFYING, backfill.getToStatus());
    }

    @Test
    @DisplayName("「无 —— 理由」合法申报 → 通过，不查库，正常落事件")
    void legalNonePass() {
        String text = "文档回填：无 —— 本轮只读核查，未改动任何文档";
        DispatchService.Outcome out = service.submitAccept(ORDER, "烛龙", CONCL, text,
                "NONE", NONE_EVIDENCE, "k");
        assertTrue(out.ok(), out.message());
        verify(docMapper, never()).selectById(anyLong());
        ArgumentCaptor<DispatchEvent> ec = ArgumentCaptor.forClass(DispatchEvent.class);
        verify(eventMapper, times(3)).insert(ec.capture());
        DispatchEvent backfill = ec.getAllValues().stream()
                .filter(e -> DispatchEvent.EV_DOC_BACKFILL.equals(e.getEventType())).findFirst().orElseThrow();
        assertEquals(text, backfill.getEvidence());
    }

    // ===== ④ 源码守卫 =====

    @Test
    @DisplayName("源码守卫：文档回填校验在发版校验之前、且在任何写库之前（剥注释后断言）")
    void sourceGuard() throws Exception {
        String src = new String(Files.readAllBytes(
                Path.of("src/main/java/com/exphub/service/DispatchService.java")), StandardCharsets.UTF_8);
        String body = src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        int parse = body.indexOf("parseDocBackfill(body)");
        int release = body.indexOf("validateReleaseConclusion(flag, evidence)");
        int firstWrite = body.indexOf("closeOpenItem(h, role, null, DispatchItem.ST_DONE)");
        assertTrue(parse > 0 && parse < release && release < firstWrite,
                "文档回填校验 → 发版校验 → 首次写库，顺序不能反");
        assertTrue(body.contains("EV_DOC_BACKFILL"), "留痕事件还在");
    }
}
