package com.exphub.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.exphub.entity.DispatchHeader;
import com.exphub.entity.DispatchEvent;
import com.exphub.entity.DispatchItem;
import com.exphub.entity.Doc;
import com.exphub.mapper.DispatchHeaderMapper;
import com.exphub.mapper.DispatchItemMapper;
import com.exphub.mapper.DocMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 派单系统（替代已删除的协作信箱）。设计基线见 ExpHub #3308。
 *
 * <p><b>三条不可动的设计</b>：
 * <ol>
 *   <li><b>查询零副作用</b>：{@link #list} / {@link #items} 无论调多少次都不写任何账本。
 *       旧信箱死在这里 —— 它的 mail_start 一查就写去重表，查一次就算投递过一次。</li>
 *   <li><b>状态写在字段里</b>：没有「未读」「水位」「封存」这类需要推断的概念。</li>
 *   <li><b>状态转移靠原子 UPDATE 的条件</b>：{@code WHERE status=期望值}，看影响行数决定谁赢，
 *       不靠应用层先查后改。</li>
 * </ol>
 *
 * <p><b>谁能做什么</b>（越哥 2026-11-16 口述，不在表里的转移一律拒）：
 * <pre>
 *   审核 / 验收 / 取消 → 只越哥，且走后台网页，**不在本 Service 的 MCP 路径里**
 *   认领               → 被指派的哨兵：READY → RUNNING
 *   请求确认           → 哨兵：RUNNING → CONFIRMING
 *   回复继续           → AI 单=阁主（人工单必须走后台）：CONFIRMING → RUNNING
 *   提交验收           → 哨兵：RUNNING → VERIFYING
 *   终止本轮           → 哨兵：item 终止 + header RUNNING → CONFIRMING
 * </pre>
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    /** 非终态才允许取消 */
    public static final List<String> LIVE_STATUSES = List.of(
            DispatchHeader.ST_DRAFT, DispatchHeader.ST_REVIEWING, DispatchHeader.ST_READY,
            DispatchHeader.ST_RUNNING, DispatchHeader.ST_CONFIRMING, DispatchHeader.ST_VERIFYING);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 角色别名 → 汉字正名。
     *
     * <p><b>为什么必须有这张表</b>（2026-11-16 实测）：HTTP 头只能放 ASCII，
     * 客户端配 {@code x-exphub-role: 穷奇} 会被 Netty 直接 400 拒掉；配拼音 {@code qiongqi}
     * 能进来，但和单子上的「穷奇」永远匹配不上 —— 认领、回复全会被判「不是你」。
     * 所以入口必须归一。
     *
     * <p><b>这是权宜</b>：正解是角色名落库（旧的 mail_roles 已随信箱删除）。
     * 新增角色时**必须同步这里**，否则新角色一律匹配不上。
     *
     * <p>可见性为包级（不是 private）：{@code DispatchRoleAliasTest} 要读值集合，
     * 断言「{@link #ASSIGNABLE_ROLES} 里每个角色都有映射」—— 两处漏一处，测试就红。
     */
    static final java.util.Map<String, String> ROLE_ALIASES = java.util.Map.ofEntries(
            java.util.Map.entry("zhulong", "烛龙"),
            java.util.Map.entry("baize", "白泽"),
            java.util.Map.entry("gezhu", "阁主"),
            java.util.Map.entry("pixiu", "貔貅"),
            java.util.Map.entry("yazi", "睚眦"),
            java.util.Map.entry("qilin", "麒麟"),
            java.util.Map.entry("fenghuang", "凤凰"),
            java.util.Map.entry("chongmingniao", "重明鸟"),
            java.util.Map.entry("jiuweihu", "九尾狐"),
            java.util.Map.entry("dijiang", "帝江"),
            java.util.Map.entry("qiongqi", "穷奇"),
            java.util.Map.entry("luwu", "陆吾"),
            java.util.Map.entry("taotie", "饕餮"),
            // 2026-11-19 W-20261119-000010：应龙是第 12 个角色，加角色时漏了这张表，
            // 派单按 role=yinglong 查「指派给谁」一直落空（W-20261119-000007 卡在待接单）。
            java.util.Map.entry("yinglong", "应龙"),
            // 2026-11-26：蛟龙（项目 33 天津中医药大学校友会）上岗，别名与 ASSIGNABLE_ROLES 同步加。
            java.util.Map.entry("jiaolong", "蛟龙"),
            // 2026-12-07 W-20261207-000002：夫诸（fuzhu）上岗第一单 W-20261207-000001 查不到，
            // 与应龙/蛟龙同款根因：dispatch_list 按 code 匹配 assignee='夫诸' 必然落空。
            // 别名与 ASSIGNABLE_ROLES 必须同步加，否则后台也选不到它。
            java.util.Map.entry("fuzhu", "夫诸"),
            // 2026-12-09 W-20261209-000021：朏朏（feifei，erp 项目 36）上岗，code 必须先归一成汉字，
            // 否则 dispatch_list(role='feifei') 按字面匹配 assignee='朏朏' 必然落空。
            java.util.Map.entry("feifei", "朏朏"),
            java.util.Map.entry("yuege", "越哥"),
            java.util.Map.entry("human", "越哥"));

    /**
     * 把客户端传来的角色（拼音或汉字）归一成汉字正名。认不出就原样返回。
     *
     * <p>所有入口（建单 / 认领 / 动作 / 回复）都必须过这一层，否则会出现
     * 「库里存 qiongqi、单子上写穷奇」这种半套数据，之后谁都对不上。
     */
    public static String canonicalRole(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return t;
        return ROLE_ALIASES.getOrDefault(t.toLowerCase(java.util.Locale.ROOT), t);
    }

    @Autowired
    private DispatchHeaderMapper headerMapper;

    @Autowired
    private DispatchItemMapper itemMapper;

    /** 派单操作流水（W-20261120-000025）：只在状态转移成功后追加，绝不 update/delete。 */
    @Autowired
    private com.exphub.mapper.DispatchEventMapper eventMapper;

    /**
     * 全局设置（自动审核开关，W-20261126-000003）。
     * {@code required=false}：手工构造的单测没有它也能跑，取不到开关一律按「关闭」处理。
     */
    @Autowired(required = false)
    private com.exphub.mapper.DispatchSettingMapper settingMapper;

    /**
     * 项目（发版取号要读 current_version）。
     * {@code required=false}：手工构造的单测没有它也能跑，只是取号会明确报「无基准」。
     */
    @Autowired(required = false)
    private com.exphub.mapper.ProjectMapper projectMapper;

    /**
     * 文档回填核对（W-20261126-000004）：交卷申报的文档 ID 要查 docs 表看验证时间。
     * {@code required=false}：手工构造的单测没有它也能跑，只在「无 —— 理由」路径不触发查库。
     */
    @Autowired(required = false)
    private DocMapper docMapper;

    /**
     * 事件发布器（2026-11-19，用于「待验收 → 发邮件」）。
     * 用 {@code required=false}：手工构造的单测里没有它也能跑，缺它只是不发提醒。
     */
    @Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;

    // ==================== 结果封装 ====================

    /** 一次操作的结果：成功与否 + 给人看的那句话 + 落地后的对象。 */
    public record Outcome(boolean ok, String message, DispatchHeader header, DispatchItem item) {
        static Outcome fail(String msg) { return new Outcome(false, msg, null, null); }
        static Outcome success(String msg, DispatchHeader h, DispatchItem i) { return new Outcome(true, msg, h, i); }
    }

    // ==================== 授权发版 ≠ 二次确认（W-20261123-000004）====================

    /**
     * 建单描述里的「二次确认关卡」话术（{@link #releaseGateInDescription}）。
     *
     * <p><b>为什么要有这张表</b>：W-20261123-000003 授权位勾了发版、越哥也审核通过了，
     * 但建单方自己在描述里写了一句「发版前必须越哥点头」，白泽照描述停在部署前 ——
     * 同一件事让越哥批了两遍。授权位是「允许做」，描述里的软关卡是「还得再问一次」，
     * 两者放在同一张单上必然互相打架，所以在建单那一刻就拒掉。
     *
     * <p>只匹配**明确的**二次确认话术，不按「含发版 + 含确认」判 ——
     * 「发版前必须先跑 mvn clean test」是工程要求，不是请示，不能误伤（单测钉着）。
     */
    static final List<String> RELEASE_GATE_PHRASES = List.of(
            "等越哥点头", "等越哥确认", "等越哥批准", "等越哥同意",
            "等确认后发版", "等确认后再发版", "等确认后再部署", "等确认后再上线",
            "发版需请示", "发版要请示", "发版前先问", "发版前要问", "发版前需请示",
            "发版前先确认", "发版前需确认", "发版前要确认", "发版前必须先确认",
            "部署前先确认", "部署前需确认", "部署前必须先确认",
            "确认后再发版", "确认后再部署", "确认后再上线",
            "越哥点头后再发", "点头后再发版", "越哥点头后才发版");

    /** 「发版前必须」这类前缀单独出现时，句内还要有「请示人」的词才算二次确认。 */
    private static final List<String> RELEASE_GATE_PREFIXES = List.of(
            "发版前必须", "部署前必须", "上线前必须");

    /**
     * 这里**不放「确认」二字**：「发版前必须先跑测试并确认 health UP」是工程要求。
     * 带「确认」的请示话术已经全部列进 {@link #RELEASE_GATE_PHRASES} 显式匹配。
     */
    private static final List<String> RELEASE_GATE_CONFIRM_WORDS = List.of(
            "越哥", "点头", "同意", "批准", "请示");

    /** 回显命中句时最多打这么多字，避免把整段描述复制进回执。 */
    private static final int MAX_GATE_ECHO = 120;

    // ==================== 建单漏勾授权位 → 服务端硬拦（W-20261205-000007）====================

    /**
     * 「本单只读 / 纯文档 / 纯评估」的显式声明短语（{@link #isReadOnlyDeclaration}）。
     *
     * <p>与 2.5.21 的 {@link #RELEASE_GATE_PHRASES} 同源：同样在建单描述里检测明确短语，
     * 不另起一套拦法。只匹配完整短语，不按「含只读二字」宽匹配 —— 交卷话术
     * 「本轮只读核查」不是建单声明，不能误伤。
     */
    static final List<String> READ_ONLY_DECLARATIONS = List.of(
            "本单只读", "纯文档", "纯评估", "只读单", "只读任务", "只读核查单");

    /**
     * 扫描建单描述，返回命中的那句话；没命中返回 {@code null}。
     *
     * <p>按行、再按中英文句读切分：回执要能点名「到底哪一句」，只报「描述里有」让人无从删改。
     */
    public static String releaseGateInDescription(String description) {
        if (description == null || description.isBlank()) return null;
        for (String line : description.split("[\\r\\n]+")) {
            for (String raw : line.split("[。；;！!？?]")) {
                String sentence = raw.trim();
                if (sentence.isEmpty()) continue;
                if (isReleaseGateSentence(sentence)) return sentence;
            }
        }
        return null;
    }

    private static boolean isReleaseGateSentence(String sentence) {
        for (String p : RELEASE_GATE_PHRASES) {
            if (sentence.contains(p)) return true;
        }
        for (String prefix : RELEASE_GATE_PREFIXES) {
            if (sentence.contains(prefix) && containsAny(sentence, RELEASE_GATE_CONFIRM_WORDS.toArray(new String[0]))) {
                return true;
            }
        }
        return false;
    }

    private static String echoGate(String sentence) {
        return sentence.length() <= MAX_GATE_ECHO ? sentence : sentence.substring(0, MAX_GATE_ECHO) + "…";
    }

    /** need_confirm 的「发版意图」词。 */
    private static final List<String> RELEASE_INTENT_TOKENS = List.of(
            "发版", "部署", "上线", "deploy", "release");

    /**
     * 「必须问人」的四类：删除数据 / 生产配置 / 凭证 / 花钱。
     *
     * <p>这四类即使句子里带「部署」「上线」也照常允许 need_confirm ——
     * 授权位给的是「可以发版」，不是「可以替人碰生产配置或花钱」。
     */
    private static final List<String> MANDATORY_CONFIRM_TOKENS = List.of(
            "删除数据", "删数据", "删除生产数据", "清库", "清空数据", "删库",
            "生产配置", "配置变更", "改生产配置", "prodconfig",
            "凭证", "密钥", "密码", "apikey", "api key", "token",
            "花钱", "费用", "预算", "付费", "spend", "成本", "钱");

    /**
     * need_confirm 的硬拦（W-20261123-000004 第 2 条）。
     *
     * @return {@code null}=放行；否则是拒收回执。**在任何写库之前调用。**
     */
    public static String releaseNeedConfirmViolation(boolean authRelease, String question, String proposal) {
        if (!authRelease) return null;
        String text = (question == null ? "" : question) + "\n" + (proposal == null ? "" : proposal);
        String low = text.toLowerCase(java.util.Locale.ROOT);
        boolean releaseIntent = false;
        for (String t : RELEASE_INTENT_TOKENS) {
            if (low.contains(t.toLowerCase(java.util.Locale.ROOT))) {
                releaseIntent = true;
                break;
            }
        }
        if (!releaseIntent) return null;
        for (String t : MANDATORY_CONFIRM_TOKENS) {
            if (low.contains(t.toLowerCase(java.util.Locale.ROOT))) return null;
        }
        return "本单已授权发版，发版不得作为待确认事项；请直接执行部署后交卷"
                + "（发完版用 submit_accept 带 RELEASED + commit sha / 线上版本回读）。"
                + "只有删除数据、生产配置、凭证、花钱这四类仍可作为待确认事项。数据未改动。";
    }

    // ==================== 建单 ====================

    /**
     * 建单。AI 建的单只能落 REVIEWING（等越哥在后台审）；人建单由后台传 origin=HUMAN 并可直接进 READY。
     *
     * <p>授权位在这里一次性写入，之后任何路径都不得再改 —— 见 {@link DispatchHeader} 类注释。
     */
    @Transactional
    public Outcome create(String creator, String origin, String assignee, String title, String description,
                          Integer priority, Long projectId, java.util.Map<String, Boolean> auths,
                          String apiKey, String version) {
        return create(creator, origin, assignee, title, description,
                priority, projectId, auths, apiKey, version, null);
    }

    /** 里程碑字符上限：与 DDL 的 VARCHAR(64) 对齐，按 Unicode 码点计（emoji 算 1 个）。 */
    public static final int MAX_MILESTONE_CHARS = 64;

    /**
     * 建单（带里程碑，W-20261120-000026）。milestone 可空：空串等同独立单。
     *
     * <p><b>超长明拒，绝不静默截断</b>：把「里程碑A很长…」截成 64 字可能与另一单截成同一串，
     * 于是两张不相干的单被聚合到同一张燃尽图上 —— 静默修正把错误伪装成正常，比直接失败糟。
     * 收到什么、为什么拒，全部回显给调用方。
     */
    @Transactional
    public Outcome create(String creator, String origin, String assignee, String title, String description,
                          Integer priority, Long projectId, java.util.Map<String, Boolean> auths,
                          String apiKey, String version, String milestone) {
        String ms = milestone == null ? null : milestone.trim();
        int msChars = ms == null ? 0 : ms.codePointCount(0, ms.length());
        if (msChars > MAX_MILESTONE_CHARS) {
            String shown = ms.length() <= 80 ? ms : ms.substring(0, 80) + "…";
            return Outcome.fail("里程碑超过 " + MAX_MILESTONE_CHARS + " 字符（收到 " + msChars
                    + "，内容：" + shown + "）—— 已拒绝建单，不会静默截断"
                    + "（截断会把两个不同里程碑拼成同一个，燃尽图数据串味）");
        }
        if (ms != null && ms.isEmpty()) ms = null;
        creator = canonicalRole(creator);
        assignee = canonicalRole(assignee);
        if (creator == null || creator.isBlank()) return Outcome.fail("创建人不能为空");
        if (assignee == null || assignee.isBlank()) return Outcome.fail("必须指派一个哨兵（assignee）");
        if (title == null || title.isBlank()) return Outcome.fail("标题不能为空");
        if (description == null || description.isBlank()) return Outcome.fail("内容描述不能为空");
        boolean human = DispatchHeader.ORIGIN_HUMAN.equalsIgnoreCase(origin);
        if (!human && !DispatchHeader.ORIGIN_AI.equalsIgnoreCase(origin)) {
            return Outcome.fail("来源只能是 HUMAN 或 AI（收到：" + origin + "）");
        }

        // 【W-20261205-000007】默认值翻转 + 组合校验：只对 AI 建单路径生效。
        // 背景（#3988）：阁主经 dispatch_create 建单漏勾授权位已 7 次，漏勾等于整单作废。
        // 越哥的后台人工建单路径保持既有行为 —— 网页上没勾就是没勾，不替他默认放开授权。
        java.util.Map<String, Boolean> a = auths == null ? java.util.Map.of() : auths;
        boolean aiCreated = !human;
        boolean readOnly = isReadOnlyDeclaration(description, a);

        // 【W-20261123-000004 第 1 条】授权位含发版 = 已授权，描述里不许再写「发版前必须越哥点头」这类软关卡。
        // 校验在任何写库之前：命中直接拒建单，不写 header/event。
        // 版本号仍按「显式勾发版」计算：默认翻转只改落库授权位，不替建单人生成发版版本。
        boolean willRelease = !readOnly && Boolean.TRUE.equals(a.get("release"));
        if (willRelease) {
            String gate = releaseGateInDescription(description);
            if (gate != null) {
                return Outcome.fail("本单授权位含发版，但描述里写了二次确认关卡：「" + echoGate(gate) + "」"
                        + " —— 命中即拒绝建单。授权位含发版即为授权，请删掉该句后重建。");
            }
        }

        // 【W-20261205-000007 组合校验】勾了改代码/commit/push 任一，却既没显式勾发版、也没显式勾数据写入，
        // 且未声明只读 → 拒建（改完的代码没有交付出口）。判据用「显式传入」而非翻转后的落库值：
        // 只传 modifyCode=true、其余不传，落库 release 虽被翻成 true，仍属漏勾，必须拦。
        if (aiCreated && !readOnly
                && (flag(a, "modifyCode") || flag(a, "commit") || flag(a, "push"))
                && !Boolean.TRUE.equals(a.get("release"))
                && !Boolean.TRUE.equals(a.get("dataWrite"))) {
            java.util.List<String> codeAuths = new java.util.ArrayList<>();
            if (flag(a, "modifyCode")) codeAuths.add("改代码");
            if (flag(a, "commit")) codeAuths.add("commit");
            if (flag(a, "push")) codeAuths.add("push");
            return Outcome.fail("建单被拒：勾了「" + String.join("、", codeAuths)
                    + "」，却没有「发版」也没有「数据写入」，且未声明只读 —— 改完的代码没有交付出口。"
                    + "两条路二选一：① 勾上 allowRelease=true 或 allowDataWrite=true"
                    + "（确实不发版、不写数据的单显式传 false 即可）；"
                    + "② 显式声明只读（传 allowReadOnly=true，或在描述里写「本单只读 / 纯文档 / 纯评估」），"
                    + "声明后本单所有授权位强制为 false。数据未改动。");
        }

        DispatchHeader h = new DispatchHeader();

        // 归属 Key（2026-11-19 修）：后台人工建单没有 Key 身份（后台登录是 users 表，没有 api_key 列），
        // 但 MCP 查单按 Key 隔离（buildFilter / getForApi），空 Key 的单哨兵永远看不见 ——
        // W-20261119-000001 就是这么挂在 READY 没人接的。
        // 所以人工单若没显式给 Key，就归属到「派单共享 Key」（最近一张 AI 单用的那把，
        // 全系统 13 个助手共用同一把）。取不到时保持空串并在回执里明说，不许静默。
        String owner = apiKey == null ? "" : apiKey.trim();
        boolean ownerAutoFilled = false;
        if (human && owner.isEmpty()) {
            String shared = sharedDispatchKey();
            if (!shared.isEmpty()) {
                owner = shared;
                ownerAutoFilled = true;
            }
        }
        h.setApiKey(owner);
        h.setOrderNo(nextOrderNo());
        h.setOrigin(human ? DispatchHeader.ORIGIN_HUMAN : DispatchHeader.ORIGIN_AI);
        h.setCreator(creator.trim());
        LocalDateTime now = LocalDateTime.now();
        h.setCreatedAt(now);
        // 自动审核开关（W-20261126-000003）：打开时建单即过审进 READY（越哥在后台开了开关＝授权系统代审）；
        // 关闭时保持原流程 —— 一律先到 REVIEWING，等人工审核。开关是全局的，HUMAN / AI 建单都受它管。
        boolean autoApprove = isAutoApprove();
        h.setStatus(autoApprove ? DispatchHeader.ST_READY : DispatchHeader.ST_REVIEWING);
        if (autoApprove) {
            h.setReviewer(AUTO_REVIEWER);
            h.setReviewedAt(now);
        }
        h.setTitle(title.trim());
        h.setDescription(description);
        h.setAssignee(assignee.trim());
        h.setPriority(priority == null ? 3 : priority);
        h.setProjectId(projectId);
        h.setMilestone(ms);
        // 版本号：只有勾了「发版」才有意义。没填就按「基准末尾 +1」自动算；
        // 算不出来就明拒，不许静默给一个 1.0.0（W-20261119-000006 就是错号被静默接受）。
        if (willRelease) {
            if (version != null && !version.isBlank()) {
                h.setVersion(version.trim());
                h.setVersionBasis("手动指定");
            } else {
                VersionBasis b = suggestVersionInfo(projectId);
                if (!b.ok()) {
                    return Outcome.fail("勾了发版但没填版本号，且无法自动推算：" + b.problem()
                            + "（不会静默按 1.0.0 兜底）");
                }
                h.setVersion(b.value());
                h.setVersionBasis(b.basis());
            }
        }
        h.setUpdatedAt(now);

        // 【W-20261205-000007】默认值翻转：release / dataWrite 未显式传（缺 key 或值为 null）
        // → AI 单落库 true；显式传 false 才是「不发版/不写数据」；只读声明优先级最高，强制全 false。
        h.setAuthModifyCode(readOnly ? false : flag(a, "modifyCode"));
        h.setAuthCommit(readOnly ? false : flag(a, "commit"));
        h.setAuthPush(readOnly ? false : flag(a, "push"));
        h.setAuthRelease(readOnly ? false : explicitOr(a, "release", aiCreated));
        h.setAuthDataWrite(readOnly ? false : explicitOr(a, "dataWrite", aiCreated));
        h.setAuthMigration(readOnly ? false : flag(a, "migration"));
        h.setAuthCredential(readOnly ? false : flag(a, "credential"));
        h.setAuthProdConfig(readOnly ? false : flag(a, "prodConfig"));
        h.setAuthSecurityGroup(readOnly ? false : flag(a, "securityGroup"));
        h.setAuthFirewall(readOnly ? false : flag(a, "firewall"));
        h.setAuthSpend(readOnly ? false : flag(a, "spend"));

        headerMapper.insert(h);
        // W-20261120-000025：建单事件。AI 建单落 REVIEWING 也是 CREATE（to=REVIEWING），
        // 审核通过是后续单独一条 REVIEW_PASS —— 不要混成一条，否则流水里看不到「谁建的、谁审的」。
        recordEvent(h.getOrderNo(), DispatchEvent.EV_CREATE, null, DispatchHeader.ST_REVIEWING,
                h.getCreator(), human ? DispatchEvent.ACTOR_HUMAN : DispatchEvent.ACTOR_AI,
                ms == null ? null : "里程碑：" + ms, h.getCreatedAt());
        // 自动审核也要留一条 REVIEW_PASS，否则流水里看不到「谁审的」——
        // 审核动作由越哥开的开关代劳，actor 记「自动审核」、类型 SYSTEM，与人工审核区分开。
        if (autoApprove) {
            recordEvent(h.getOrderNo(), DispatchEvent.EV_REVIEW_PASS, DispatchHeader.ST_REVIEWING,
                    DispatchHeader.ST_READY, AUTO_REVIEWER, DispatchEvent.ACTOR_SYSTEM,
                    "自动审核开关开启，系统代审（建单即待接单）", now);
        }
        log.info("DispatchService.create: order={}, origin={}, creator={}, assignee={}, ownerKey={}, autoApprove={}",
                h.getOrderNo(), h.getOrigin(), h.getCreator(), h.getAssignee(), maskKey(h.getApiKey()), autoApprove);
        String versionNote = willRelease
                ? "。发版版本 " + h.getVersion() + "（" + h.getVersionBasis() + "）"
                : "";
        return Outcome.success("已建单 " + h.getOrderNo() + "（状态：" + (autoApprove ? "待接单·自动审核" : "待审核") + "）"
                + ownerNote(human, h.getApiKey(), ownerAutoFilled) + versionNote, h, null);
    }

    /**
     * 建单回执里说明「归属哪把 Key」，否则「写进去了没有」只能查库才知道。
     *
     * <p>人工单要特别解释：后台没有 Key 身份，归属的是派单共享 Key。
     * 取不到共享 Key 时必须明说「哨兵看不见」，不能让人以为建单成功就等于能派出去。
     */
    private static String ownerNote(boolean human, String owner, boolean autoFilled) {
        if (!human) return "";
        if (owner == null || owner.isBlank()) {
            return "。⚠️ 库里还没有任何 AI 单，找不到派单共享 Key —— 本单 api_key 仍为空，"
                 + "哨兵在 MCP 侧看不见；请先用 dispatch_create 建一张 AI 单，再重建本单";
        }
        return "。归属 Key " + maskKey(owner)
             + (autoFilled ? "（后台没有 Key 身份，人工单自动归属派单共享 Key，哨兵才看得见）" : "（你显式传入，按传入的写）");
    }

    /**
     * 派单共享 Key：取**最近一张 AI 单**的 api_key。
     *
     * <p>为什么不用配置：全系统 13 个助手共用同一把 Key，它已经写在历史单里；
     * 再引一份配置就要改服务器 env，且可能与调用方实际用的那把不一致（那才是更难查的错）。
     * 库里还没有 AI 单时返回空串，由调用方把「没法归属」如实报出来。
     */
    public String sharedDispatchKey() {
        DispatchHeader last = headerMapper.selectOne(new QueryWrapper<DispatchHeader>()
                .select("api_key")
                .eq("origin", DispatchHeader.ORIGIN_AI)
                .ne("api_key", "")
                .orderByDesc("id")
                .last("LIMIT 1"));
        return last == null || last.getApiKey() == null ? "" : last.getApiKey().trim();
    }

    /**
     * Key 只露尾 4 位：回执要能核对「是不是这把」，但不能把完整 Key 打进日志、页面或经验。
     */
    public static String maskKey(String key) {
        if (key == null || key.isBlank()) return "（空）";
        String k = key.trim();
        return k.length() <= 4 ? "…" + k : "…" + k.substring(k.length() - 4);
    }

    private static Boolean flag(java.util.Map<String, Boolean> m, String key) {
        return Boolean.TRUE.equals(m.get(key));
    }

    /**
     * W-20261205-000007：授权位「未显式传 = 用默认值」。
     *
     * <p>判据是「key 不存在或值为 null」。dispatch_create / 后台表单会把未勾选的可选参数
     * 以 {@code null} 塞进 map，所以 null 与缺 key 都必须当「没传」。
     */
    static boolean explicitOr(java.util.Map<String, Boolean> m, String key, boolean defaultWhenAbsent) {
        return m != null && m.containsKey(key) && m.get(key) != null
                ? Boolean.TRUE.equals(m.get(key))
                : defaultWhenAbsent;
    }

    /**
     * W-20261205-000007：只读声明 = 显式 allowReadOnly=true，或描述里写明完整短语。
     *
     * <p>只读是「本单不授予任何写权限」的最高优先级声明：覆盖默认值翻转，
     * 也让组合校验豁免。只匹配完整短语，交卷话术里的「本轮只读核查」不算。
     */
    static boolean isReadOnlyDeclaration(String description, java.util.Map<String, Boolean> m) {
        if (m != null && Boolean.TRUE.equals(m.get("readOnly"))) return true;
        if (description == null || description.isBlank()) return false;
        String d = description.toLowerCase(java.util.Locale.ROOT);
        for (String phrase : READ_ONLY_DECLARATIONS) {
            if (d.contains(phrase)) return true;
        }
        return false;
    }

    /**
     * 生成单号：W-yyyyMMdd-000001，按天递增，序号 6 位（旧系统 3 位会截断、封错单）。
     *
     * <p>并发下靠唯一索引兜底：撞了就重试，最多 5 次。
     */
    private String nextOrderNo() {
        String prefix = "W-" + LocalDate.now().format(DAY) + "-";
        for (int attempt = 0; attempt < 5; attempt++) {
            DispatchHeader last = headerMapper.selectOne(new QueryWrapper<DispatchHeader>()
                    .likeRight("order_no", prefix)
                    .orderByDesc("order_no")
                    .last("LIMIT 1"));
            int seq = 1;
            if (last != null && last.getOrderNo() != null) {
                String tail = last.getOrderNo().substring(prefix.length());
                try {
                    seq = Integer.parseInt(tail) + 1;
                } catch (NumberFormatException ignore) {
                    // 脏数据不阻断，退回 1；唯一索引会拦住真重复
                }
            }
            String candidate = prefix + String.format("%06d", seq);
            Long exists = headerMapper.selectCount(new QueryWrapper<DispatchHeader>()
                    .eq("order_no", candidate));
            if (exists == null || exists == 0) return candidate;
        }
        throw new IllegalStateException("单号生成失败：连续 5 次撞号，请检查 dispatch_header.order_no");
    }

    // ==================== 查询（零副作用）====================

    /**
     * 单次查询最多返回多少张。MCP 的 limit 与后台每页条数共用这一个上限 ——
     * 两处各拍一个数（后台曾传 100、被这里悄悄截成 50），界面和意图就对不上了。
     */
    public static final int MAX_PAGE_SIZE = 50;

    /**
     * 列单。**不写任何账本、不推任何游标** —— 这是与旧信箱最大的区别，不要在这里加任何写操作。
     *
     * @param role 只看与我有关的：我指派的（assignee）或我创建的（creator）；null=不限
     */
    public List<DispatchHeader> list(String role, String status, String orderNo, int limit, String apiKey) {
        return list(role, status, orderNo, null, null, limit, 0, apiKey);
    }

    /** 带偏移量的重载（后台翻页用，不搜关键词）。 */
    public List<DispatchHeader> list(String role, String status, String orderNo,
                                     int limit, int offset, String apiKey) {
        return list(role, status, orderNo, null, null, limit, offset, apiKey);
    }

    /**
     * 列单 + 关键词模糊搜索（2026-11-17 越哥要求：后台与手机端派单列表要能搜）。
     *
     * <p>搜索口径：关键词按空白切词，**词之间 AND、词语内部 OR 全列** ——
     * 搜「派单 手机」= 同时含有这两个词的单，任一词落在哪一列都算命中。
     * 可搜列：单号 / 标题 / 描述 / 指派 / 创建人 / 接单人（不含日志类长文本 item）。
     *
     * <p>状态与关键词是「且」的关系，筛「已完成」再搜词，只在已完成的单里找。
     *
     * @param keyword 可为空；空 = 不过滤
     */
    public List<DispatchHeader> list(String role, String status, String orderNo, String keyword,
                                     int limit, String apiKey) {
        return list(role, status, orderNo, keyword, null, limit, 0, apiKey);
    }

    /** 带分页的重载（后台派单列表用），不含里程碑。 */
    public List<DispatchHeader> list(String role, String status, String orderNo, String keyword,
                                     int limit, int offset, String apiKey) {
        return list(role, status, orderNo, keyword, null, limit, offset, apiKey);
    }

    /**
     * 列单 + 搜索 + 里程碑筛选 + 分页（2026-11-21 加，后台派单列表要按里程碑筛）。
     *
     * <p>里程碑与状态、关键词是「且」的关系；milestone 空 = 不过滤（「全部」含未填里程碑的老单）。
     *
     * @param limit  每页条数；<=0 表示不限条数（MCP 传 0 就是要不截断）；上限 {@link #MAX_PAGE_SIZE}
     * @param offset 跳过前 N 条，从 0 开始；越界不报错，返回空列表
     */
    public List<DispatchHeader> list(String role, String status, String orderNo, String keyword,
                                     String milestone, int limit, int offset, String apiKey) {
        QueryWrapper<DispatchHeader> q = buildFilter(role, status, orderNo, keyword, milestone, apiKey);
        applyOrder(q, status);
        String page = limitClause(limit, offset);
        if (page != null) q.last(page);
        return headerMapper.selectList(q);
    }

    /** 带发版态筛选的重载（后台列表页发版下拉用），与 {@link #list} 同一套条件，只多一个 release_flag。 */
    public List<DispatchHeader> list(String role, String status, String orderNo, String keyword,
                                     String milestone, String releaseFlag, int limit, int offset, String apiKey) {
        return list(role, status, orderNo, keyword, milestone, releaseFlag, null, limit, offset, apiKey);
    }

    /**
     * 列单 + 搜索 + 里程碑 + 发版态 + 哨兵筛选 + 分页（W-20261205-000022 加，后台要按指派的哨兵找单）。
     *
     * <p>assignee 与状态、关键词、里程碑、发版态都是「且」的关系；assignee 空 = 不过滤。
     *
     * @param limit  每页条数；<=0 表示不限条数（MCP 传 0 就是要不截断）；上限 {@link #MAX_PAGE_SIZE}
     * @param offset 跳过前 N 条，从 0 开始；越界不报错，返回空列表
     */
    public List<DispatchHeader> list(String role, String status, String orderNo, String keyword,
                                     String milestone, String releaseFlag, String assignee,
                                     int limit, int offset, String apiKey) {
        QueryWrapper<DispatchHeader> q = buildFilter(role, status, orderNo, keyword,
                milestone, releaseFlag, assignee, apiKey);
        applyOrder(q, status);
        String page = limitClause(limit, offset);
        if (page != null) q.last(page);
        return headerMapper.selectList(q);
    }

    /**
     * 这个查询是不是「只看待接单」。归一规则与 {@link #buildFilter} 一致（trim + 忽略大小写）。
     */
    static boolean isReadyQueue(String status) {
        return status != null && DispatchHeader.ST_READY.equalsIgnoreCase(status.trim());
    }

    /**
     * 列表排序（唯一出口，后台 / 手机端 / MCP 三处共用）。
     *
     * <p><b>待接单必须先进先出</b>（2026-11-20 越哥定，W-20261120-000010）：
     * 哨兵的 watch.js 每 20 秒轮询 {@code dispatch_list(status=READY)} 并取首张认领，
     * 原来统一 {@code id DESC} 导致**后进先出** —— 新单一直插队，老单饿死在队尾。
     * 现在 READY 按 {@code priority ASC（1=高）+ created_at ASC + id ASC}：先做急的，
     * 同级按建单先后。其余状态保持 {@code id DESC}（后台和阁主查单要看最新的）。
     *
     * <p>为什么不靠调用方传排序参数：哨兵的 watch.js 不改、不发版就要生效，
     * 排序只能在服务端按状态决定。
     */
    static void applyOrder(QueryWrapper<DispatchHeader> q, String status) {
        if (isReadyQueue(status)) {
            q.orderByAsc("priority", "created_at", "id");
        } else {
            q.orderByDesc("id");
        }
    }

    /**
     * 当前查询生效的排序说明，**只此一份**（MCP 回执、后台页头都从这里取）。
     *
     * <p>为什么必须回显：排序是「看不见的行为」，2026-11-20 之前没人能从上一次回执里
     * 判断首张为什么是它。回执说清规则，人才对得上「老单终于排前面了」。
     */
    public static String orderNote(String status) {
        return isReadyQueue(status)
                ? "排序：待接单按优先级升序（1=高，先做急的）+ 建单时间升序（先进先出）"
                : "排序：id 倒序（最新建的单在最前）";
    }

    /**
     * 分页窗口：页码、总页数、本页显示的起止序号。
     *
     * <p>抽成纯函数而不是在两个 Controller 里各算一遍 —— 页头写的「第 a–b 张 / 共 N 张」
     * 与页码、与 SQL 的 offset 必须来自同一个算式，否则迟早出现「共 41 张、翻到第 3 页是空的」。
     */
    public record PageWindow(int page, int totalPages, long total,
                             int from, int to, int offset, int size) {}

    /** 越界页码**不报错、不返回空页**，落到最后一页；调用方拿 {@code page()} 回写 URL 保持地址与内容一致。 */
    public static PageWindow pageWindow(long total, int page, int size) {
        int sz = size <= 0 ? MAX_PAGE_SIZE : size;
        int totalPages = (int) Math.max(1, (total + sz - 1) / sz);
        int p = Math.min(Math.max(1, page), totalPages);
        int offset = (p - 1) * sz;
        int from = total == 0 ? 0 : offset + 1;
        int to = (int) Math.min(total, (long) offset + sz);
        return new PageWindow(p, totalPages, total, from, to, offset, sz);
    }

    /**
     * 后台可选的每页条数。**只认这几档**，别的一律回落到默认值 ——
     * {@code ?size=100000} 不该让一次请求把整张表塞进内存。
     *
     * <p>2026-11-19 加这个选择器的原因：库里只有 19 张单、PC 每页 20 张，
     * 于是「分页」在页面上根本看不见（页脚整块被 {@code totalPages > 1} 藏掉），
     * 越哥打开就只会说「还是没有分页」。**能看见、能验，才算做出来了。**
     */
    public static final java.util.List<Integer> PAGE_SIZE_CHOICES = java.util.List.of(10, 20, 50);

    /** 每页条数白名单校验：非白名单/空值 → 用 {@code defaultSize}。 */
    public static int normalizePageSize(Integer size, int defaultSize) {
        return (size != null && PAGE_SIZE_CHOICES.contains(size)) ? size : defaultSize;
    }

    /**
     * 与 {@link #list} **同一套过滤条件**的总数。
     *
     * <p>为什么必须同源：页头「共 N 张」与页码都读它。两处各拼一份 WHERE，
     * 迟早出现「页头说 51 张、翻到底只有 3 页」这种对不上的数（2026-11-19 之前的实际形状）。
     */
    public long count(String role, String status, String orderNo, String keyword, String apiKey) {
        return count(role, status, orderNo, keyword, null, apiKey);
    }

    /** 与带里程碑的 {@link #list} 同一套过滤条件的总数；页头「共 N 张」与翻页都读它，口径不漂。 */
    public long count(String role, String status, String orderNo, String keyword,
                      String milestone, String apiKey) {
        Long c = headerMapper.selectCount(buildFilter(role, status, orderNo, keyword, milestone, apiKey));
        return c == null ? 0L : c;
    }

    /** 与带发版态筛选的 {@link #list} 同源的总数（页头「共 N 张」与翻页都读它）。 */
    public long count(String role, String status, String orderNo, String keyword,
                      String milestone, String releaseFlag, String apiKey) {
        return count(role, status, orderNo, keyword, milestone, releaseFlag, null, apiKey);
    }

    /** 与带哨兵筛选的 {@link #list} 同源的总数（页头「共 N 张」与翻页都读它）。 */
    public long count(String role, String status, String orderNo, String keyword,
                      String milestone, String releaseFlag, String assignee, String apiKey) {
        Long c = headerMapper.selectCount(buildFilter(role, status, orderNo, keyword,
                milestone, releaseFlag, assignee, apiKey));
        return c == null ? 0L : c;
    }

    /**
     * 库里已有的全部里程碑名：去重、去空、按名称排序。
     * 派单列表页下拉与燃尽图页下拉共用这一个数据源，避免两处 distinct 口径漂移；
     * 只查 milestone 一列，不拉整表正文。
     */
    public List<String> distinctMilestones() {
        return headerMapper.selectList(new QueryWrapper<DispatchHeader>()
                        .select("DISTINCT milestone")
                        .isNotNull("milestone").ne("milestone", ""))
                .stream().map(DispatchHeader::getMilestone)
                .filter(java.util.Objects::nonNull).sorted().toList();
    }

    /**
     * 库里出现过的全部指派对象（哨兵名）：去重、去空、按名称排序。
     * PC / 手机两端列表页的下拉共用这一个数据源，不各自拼一份 distinct（口径漂移的前车之鉴见 distinctMilestones）。
     * 只查 assignee 一列，不拉整表。
     */
    public List<String> distinctAssignees() {
        return headerMapper.selectList(new QueryWrapper<DispatchHeader>()
                        .select("DISTINCT assignee")
                        .isNotNull("assignee").ne("assignee", ""))
                .stream().map(DispatchHeader::getAssignee)
                .filter(java.util.Objects::nonNull).sorted().toList();
    }

    /**
     * 里程碑下的全部单（按建单先后）。空/空白里程碑返回空表，
     * **绝不退化成「不加 WHERE 查全部」** —— 那是燃尽图最危险的错：漏传参数却返回全库。
     */
    public List<DispatchHeader> byMilestone(String milestone) {
        if (milestone == null || milestone.isBlank()) return List.of();
        return headerMapper.selectList(new QueryWrapper<DispatchHeader>()
                .eq("milestone", milestone.trim()).orderByAsc("id"));
    }

    /** 与 {@link #byMilestone} 同一口径的分页与计数（右栏「展开里程碑看单头」用）。 */
    public long countByMilestone(String milestone) {
        return countByMilestone(milestone, null);
    }

    public long countByMilestone(String milestone, String status) {
        if (milestone == null || milestone.isBlank()) return 0L;
        QueryWrapper<DispatchHeader> q = new QueryWrapper<DispatchHeader>().eq("milestone", milestone.trim());
        applyStatus(q, status);
        Long c = headerMapper.selectCount(q);
        return c == null ? 0L : c;
    }

    public List<DispatchHeader> listByMilestone(String milestone, int limit, int offset) {
        return listByMilestone(milestone, null, limit, offset);
    }

    public List<DispatchHeader> listByMilestone(String milestone, String status, int limit, int offset) {
        if (milestone == null || milestone.isBlank()) return List.of();
        QueryWrapper<DispatchHeader> q = new QueryWrapper<DispatchHeader>()
                .eq("milestone", milestone.trim()).orderByAsc("id");
        applyStatus(q, status);
        String page = limitClause(limit, offset);
        if (page != null) q.last(page);
        return headerMapper.selectList(q);
    }

    /** 列表与统计共用的过滤条件（不含排序、不含分页）。 */
    /** 状态过滤唯一出口：列表/计数/里程碑筛选共用，不许各拼一份（否则页头与翻页口径会漂）。 */
    static void applyStatus(QueryWrapper<DispatchHeader> q, String status) {
        if (status != null && !status.isBlank()) {
            q.eq("status", status.trim().toUpperCase(java.util.Locale.ROOT));
        }
    }

    static QueryWrapper<DispatchHeader> buildFilter(String role, String status, String orderNo,
                                                    String keyword, String apiKey) {
        return buildFilter(role, status, orderNo, keyword, null, apiKey);
    }

    /** 列表与统计共用的过滤条件（含里程碑），不含排序、不含分页。 */
    static QueryWrapper<DispatchHeader> buildFilter(String role, String status, String orderNo,
                                                    String keyword, String milestone, String apiKey) {
        return buildFilter(role, status, orderNo, keyword, milestone, null, apiKey);
    }

    /** 带发版态的过滤条件唯一出口；旧 6/7 参签名委托到这里，保证筛选口径只有一份。 */
    static QueryWrapper<DispatchHeader> buildFilter(String role, String status, String orderNo,
                                                     String keyword, String milestone, String releaseFlag, String apiKey) {
        return buildFilter(role, status, orderNo, keyword, milestone, releaseFlag, null, apiKey);
    }

    /**
     * 全量过滤条件唯一出口（含哨兵筛选，W-20261205-000022）；
     * 旧签名全部委托到这里，保证筛选口径只有一份。
     */
    static QueryWrapper<DispatchHeader> buildFilter(String role, String status, String orderNo,
                                                     String keyword, String milestone, String releaseFlag,
                                                     String assignee, String apiKey) {
        QueryWrapper<DispatchHeader> q = new QueryWrapper<>();
        // Key 隔离：null = 后台视角（看全部）；非 null = 只看这个 Key 的
        if (apiKey != null) q.eq("api_key", apiKey);
        if (orderNo != null && !orderNo.isBlank()) {
            q.eq("order_no", orderNo.trim());
        }
        applyStatus(q, status);
        if (role != null && !role.isBlank()) {
            String r = role.trim();
            q.and(w -> w.eq("assignee", r).or().eq("creator", r));
        }
        applyKeyword(q, keyword);
        applyMilestone(q, milestone);
        applyReleaseFlag(q, releaseFlag);
        applyAssignee(q, assignee);
        return q;
    }

    /**
     * 生成 MySQL 的 `LIMIT offset,size`；
     * limit&lt;=0（不限条数）返回 null，调用方据此决定要不要拼这一段。
     */
    static String limitClause(int limit, int offset) {
        if (limit <= 0) return null;
        return "LIMIT " + Math.max(0, offset) + "," + Math.min(limit, MAX_PAGE_SIZE);
    }

    /**
     * 把关键词条件拼进 QueryWrapper。抽成独立方法是为了能**不开数据库就测**：
     * 单测直接看生成的 SQL 片段，确认括号分组（词之间 AND）没拼错 ——
     * 拼错的表现是「筛了状态又搜词，结果把别的状态也捞回来了」，线上很难一眼看出来。
     */
    static void applyKeyword(QueryWrapper<DispatchHeader> q, String keyword) {
        if (keyword == null || keyword.isBlank()) return;
        for (String token : keyword.trim().split("\\s+")) {
            if (token.isEmpty()) continue;
            String k = escapeLike(token);
            q.and(w -> w.like("order_no", k).or().like("title", k).or()
                    .like("assignee", k).or().like("creator", k).or()
                    .like("accepter", k).or().like("description", k));
        }
    }

    /**
     * 里程碑筛选条件**唯一出口**：空/空白不加条件（「全部」要把 NULL 老单一起算进来）。
     * 非空按完整值精确匹配（eq），与 status / keyword 天然是「且」关系，
     * 不在 controller 或模板里另拼一份 —— 两处各写一份迟早口径漂移。
     */
    static void applyMilestone(QueryWrapper<DispatchHeader> q, String milestone) {
        if (milestone == null || milestone.isBlank()) return;
        q.eq("milestone", milestone.trim());
    }

    /**
     * 哨兵（指派人）筛选条件**唯一出口**（W-20261205-000022）：空/空白不加条件，
     * 非空按完整值精确匹配（eq，下拉选的是完整哨兵名），
     * 与 status / keyword / milestone / releaseFlag 天然是「且」关系。
     * 注意与 {@link #applyKeyword} 里的 {@code LIKE assignee} 区分：关键词是模糊搜，这里是精确筛。
     */
    static void applyAssignee(QueryWrapper<DispatchHeader> q, String assignee) {
        if (assignee == null || assignee.isBlank()) return;
        q.eq("assignee", assignee.trim());
    }

    /** 未标记筛选用这个值（四态里「未标记」对应 NULL 或空串）。 */
    public static final String RF_UNMARKED_FILTER = "UNMARKED";

    /** 发版态筛选唯一出口：空 = 不过滤；UNMARKED 单筛未标记；其余精确匹配；与状态/关键词天然「且」。 */
    static void applyReleaseFlag(QueryWrapper<DispatchHeader> q, String releaseFlag) {
        if (releaseFlag == null || releaseFlag.isBlank()) return;
        String f = releaseFlag.trim().toUpperCase(java.util.Locale.ROOT);
        if (RF_UNMARKED_FILTER.equals(f)) {
            q.and(w -> w.isNull("release_flag").or().eq("release_flag", ""));
        } else {
            q.eq("release_flag", f);
        }
    }

    /**
     * LIKE 通配符转义：用户输入里的百分号、下划线、反斜杠一律当字面量。
     * MySQL 的 LIKE 默认转义符就是反斜杠，所以这里加反斜杠就够，不用额外写 ESCAPE 子句。
     *
     * <p>实现已抽到 {@link com.exphub.util.LikeEscape}，这里只保留旧签名给既有调用方与测试。</p>
     */
    static String escapeLike(String raw) {
        return com.exphub.util.LikeEscape.escape(raw);
    }

    /** 内部取单，不做 Key 校验。只有后台与「已确定归属」的内部逻辑可以调。 */
    public DispatchHeader get(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) return null;
        return headerMapper.selectOne(new QueryWrapper<DispatchHeader>().eq("order_no", orderNo.trim()));
    }

    /**
     * 带 Key 校验取单。归属不符时返回 null —— **对外表现成「不存在」，不泄露单子存在性**。
     *
     * <p>MCP 路径一律走这个，不要直接调 {@link #get}。
     */
    public DispatchHeader getForApi(String orderNo, String apiKey) {
        DispatchHeader h = get(orderNo);
        if (h == null) return null;
        String owner = h.getApiKey() == null ? "" : h.getApiKey();
        String caller = apiKey == null ? "" : apiKey.trim();
        return owner.equals(caller) ? h : null;
    }

    /** 一单的全部 item（按轮次升序）。零副作用。 */
    public List<DispatchItem> items(Long headerId) {
        if (headerId == null) return List.of();
        return itemMapper.selectList(new QueryWrapper<DispatchItem>()
                .eq("header_id", headerId).orderByAsc("seq"));
    }

    /** 最后一轮 item，用于回执里显示「现在球在谁那儿」。 */
    public DispatchItem lastItem(Long headerId) {
        if (headerId == null) return null;
        return itemMapper.selectOne(new QueryWrapper<DispatchItem>()
                .eq("header_id", headerId).orderByDesc("seq").last("LIMIT 1"));
    }

    // ==================== 状态转移 ====================

    /**
     * 认领：READY → RUNNING，只有被指派的哨兵能接，靠条件 UPDATE 抢锁。
     *
     * <p>认领成功同时建第一条 item（seq=1，command=EXEC，status=RUNNING）——
     * 「一开工就建 item」是 2026-11-16 定的，否则 ERROR 状态永远无处落地。
     */
    @Transactional
    public Outcome claim(String orderNo, String role, String apiKey) {
        role = canonicalRole(role);
        if (role == null || role.isBlank()) return Outcome.fail("认领必须先确定你是谁（角色头未配置？）");
        DispatchHeader h = getForApi(orderNo, apiKey);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo + "（或不属于你）。");
        if (!role.trim().equals(h.getAssignee())) {
            return Outcome.fail("这张单指派给「" + h.getAssignee() + "」，不是你（" + role + "），不能接。");
        }
        if (!DispatchHeader.ST_READY.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待接单」能认领。");
        }

        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_READY)
                .set("status", DispatchHeader.ST_RUNNING)
                .set("accepter", role.trim())
                .set("accepted_at", now)
                .set("updated_at", now));
        if (rows == 0) {
            return Outcome.fail("认领失败：这张单刚被别人接走或状态已变，请重新查一次。");
        }
        recordEvent(h.getOrderNo(), DispatchEvent.EV_CLAIM, DispatchHeader.ST_READY,
                DispatchHeader.ST_RUNNING, role.trim(), DispatchEvent.ACTOR_AI, null, now);

        DispatchItem it = newItem(h, role.trim(), DispatchItem.CMD_EXEC, false, null, "认领开工",
                DispatchItem.ST_RUNNING);
        return Outcome.success("已认领 " + h.getOrderNo() + "，状态 → 进行中。item " + it.getItemNo() + " 已开工。",
                get(h.getOrderNo()), it);
    }

    /**
     * 哨兵请求确认：RUNNING → CONFIRMING，球交给 header 创建人那边的处理方
     * （人工单=越哥走后台，AI 单=阁主走 MCP）。
     */
    @Transactional
    public Outcome needConfirm(String orderNo, String role, String question, String proposal, String apiKey) {
        if (proposal == null || proposal.isBlank()) {
            return Outcome.fail("提问必须自带建议方案：只抛问题不许过（防 ping-pong 的硬规矩）。");
        }
        role = canonicalRole(role);
        DispatchHeader h = getForApi(orderNo, apiKey);
        Outcome guard = guardAssigneeAndStatus(h, role, DispatchHeader.ST_RUNNING, "请求确认");
        if (guard != null) return guard;

        // 【W-20261123-000004 第 2 条】授权位含发版，就不许把「要不要发版」当待确认抛回来。
        // 校验在 closeOpenItem / header update / event 之前：拒收时一行都不写。
        String releaseViolation = releaseNeedConfirmViolation(
                Boolean.TRUE.equals(h.getAuthRelease()), question, proposal);
        if (releaseViolation != null) return Outcome.fail(releaseViolation);

        // 先把上一轮 item 收尾（如果有还开着的），再开新一轮
        closeOpenItem(h, role, "请求确认，本轮结束", DispatchItem.ST_DONE);
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_RUNNING)
                .set("status", DispatchHeader.ST_CONFIRMING)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，请求确认未生效，请重新查一次。");

        String body = (question == null ? "" : question)
                + "\n\n**我的建议方案**：" + proposal;
        recordEvent(h.getOrderNo(), DispatchEvent.EV_NEED_CONFIRM, DispatchHeader.ST_RUNNING,
                DispatchHeader.ST_CONFIRMING, role.trim(), DispatchEvent.ACTOR_AI, body, now);
        DispatchItem it = newItem(h, role.trim(), DispatchItem.CMD_CONFIRM, true, "需要确认", body,
                DispatchItem.ST_DONE);
        return Outcome.success("已把球传给「" + ballOwnerLabel(h) + "」，等待确认。item " + it.getItemNo(), get(orderNo), it);
    }

    /**
     * 回复并继续：「待确认」→ 进行中。
     *
     * <p><b>只允许 AI 单走这条路</b>。人工单的回复必须由越哥在后台点，
     * 不能由 AI 代回 —— 越哥 2026-11-16 明确「人工单中间那段是我和他确认」。
     */
    @Transactional
    public Outcome reply(String orderNo, String actor, String text, String apiKey) {
        actor = canonicalRole(actor);
        DispatchHeader h = getForApi(orderNo, apiKey);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (DispatchHeader.ORIGIN_HUMAN.equals(h.getOrigin())) {
            return Outcome.fail("这是人工创建的单，「待确认」必须由越哥本人在后台回复，AI 不能代回。");
        }
        if (actor == null || !actor.trim().equals(h.getCreator())) {
            return Outcome.fail("只有这张单的创建人（" + h.getCreator() + "）能回复，你是 " + actor + "。");
        }
        if (!DispatchHeader.ST_CONFIRMING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待确认」能回复。");
        }

        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_CONFIRMING)
                .set("status", DispatchHeader.ST_RUNNING)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，回复未生效，请重新查一次。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_REPLY, DispatchHeader.ST_CONFIRMING,
                DispatchHeader.ST_RUNNING, actor.trim(), DispatchEvent.ACTOR_AI, text, now);

        DispatchItem it = newItem(h, actor.trim(), DispatchItem.CMD_EXEC, false, "继续执行", text,
                DispatchItem.ST_RUNNING);
        return Outcome.success("已回复并继续执行，球回到「" + h.getAssignee() + "」。item " + it.getItemNo(), get(orderNo), it);
    }

    /**
     * 提交验收：RUNNING → VERIFYING。之后只有越哥能在后台点通过/驳回。
     *
     * <p><b>结论 ≠ 内容（2026-11-17 越哥定）：</b>结论是**对内容的总结**，一两句话，
     * 越哥照它判断通过还是驳回；内容是**详细正文**，做过什么/改了哪些文件/怎么验证的，可以很长。
     * 改之前这里两个参数传的是同一个 {@code conclusion}，导致 item 的结论和内容一字不差 ——
     * 不是 AI 抄，是程序把同一个值写了两栏。
     */
    @Transactional
    public Outcome submitAccept(String orderNo, String role, String conclusion, String content,
                                String targetFlag, String evidence, String apiKey) {
        role = canonicalRole(role);
        DispatchHeader h = getForApi(orderNo, apiKey);
        Outcome guard = guardAssigneeAndStatus(h, role, DispatchHeader.ST_RUNNING, "提交验收");
        if (guard != null) return guard;
        if (conclusion == null || conclusion.isBlank()) {
            return Outcome.fail("提交验收必须写结论：越哥要照它判断通过还是驳回。");
        }
        String concl = clampConclusion(conclusion);
        String body = (content == null || content.isBlank()) ? null : content.trim();
        // 结论写成了正文的复制品 → 拒。结论就是总结，一字不差说明没总结。
        if (body != null && body.equals(concl)) {
            return Outcome.fail("结论和内容不能一样：结论写一两句总结（越哥只看这一行），"
                    + "内容写详细过程（改了什么、怎么验证的），长一点没问题。请分开写再提交。");
        }

        // 【W-20261121-000018】提交验收必须从源头带出发版结论（三选一 + 按态证据）。
        // 校验在任何写库之前：缺项直接拒收、数据一行不动（验收标准第 1 条）。
        // 落库时把 release_flag 一并写入，越哥打开待验收列表那一刻标记就已存在，不再靠事后补标。
        String flag = normalizeReleaseFlag(targetFlag);
        // 【W-20261123-000004 第 3 条】授权位含发版的单，不许以 NEED（需发版）交卷 ——
        // 那等于合法地把发版甩回给人。只接受 RELEASED（带证据）或 NONE（带理由）。
        // 校验仍在任何写库之前。
        if (Boolean.TRUE.equals(h.getAuthRelease()) && DispatchHeader.RF_NEED.equals(flag)) {
            return Outcome.fail("授权位含发版，不许以「需发版」交卷；请发完版带证据再交，"
                    + "或说明确实无需发版（targetFlag=NONE）。已拒收，数据未改动。");
        }

        // 【W-20261126-000004】文档回填申报硬拦：交卷正文 text 里必须有一段「文档回填：...」。
        // 不新增工具参数（工具 50 / 参数 217 是红线 13，越哥明确选「从 text 解析」这条路）。
        // 校验排在 validateReleaseConclusion 和 closeOpenItem 之前，缺项/核对不过零写入。
        DocBackfillDecl decl = parseDocBackfill(body);
        if (decl == null) {
            return Outcome.fail("本单缺少文档回填申报，已拒收，数据未改动。请在交卷正文 text 里单独写一行："
                    + "「文档回填：#3526,#3554」（列出本次改动让哪几篇文档过时）"
                    + "或「文档回填：无 —— 本轮只读核查，未改动任何文档」（理由 ≥4 字）。");
        }
        if (decl.error() != null) {
            return Outcome.fail(decl.error() + " 已拒收，数据未改动。");
        }
        String badDoc = verifyDocBackfill(decl, h);
        if (badDoc != null) return Outcome.fail(badDoc + " 已拒收，数据未改动。");

        String bad = validateReleaseConclusion(flag, evidence);
        if (bad != null) return Outcome.fail(bad + " 已拒收，数据未改动。");
        String oldFlag = normalizeReleaseFlag(h.getReleaseFlag());

        // 关闭当前工作轮时不回填结论（传 null）：那一刻的结论属于下面新建的「提交验收」item，
        // 工作轮自己只有「认领开工」这一条流水。不回填，页面上两条 item 才不会顶着一模一样的结论。
        // 注意：needConfirm / terminate 那两处照旧回填 —— 那两轮是真的结束了，得有结论。
        closeOpenItem(h, role, null, DispatchItem.ST_DONE);
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_RUNNING)
                .set("status", DispatchHeader.ST_VERIFYING)
                .set("release_flag", flag)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，提交验收未生效，请重新查一次。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_SUBMIT_ACCEPT, DispatchHeader.ST_RUNNING,
                DispatchHeader.ST_VERIFYING, role.trim(), DispatchEvent.ACTOR_AI, concl, now);
        // 发版结论随提交验收同事务落到发版流水（证据随事件原文保留，供后台核对）。
        // 这里不重复做权限改造 —— RELEASED 的证据硬门槛已在 markReleaseFlagAi 放开并校验，
        // 本处按三态分别校验「提交时该给什么」，两者用同一张 dispatch_event 同一套四态语义。
        recordEvent(h.getOrderNo(), DispatchEvent.EV_RELEASE_FLAG,
                oldFlag.isEmpty() ? null : oldFlag, flag,
                role.trim(), DispatchEvent.ACTOR_AI, "提交验收时申报的发版结论", evidence, now);
        // 文档回填留痕（W-20261126-000004）：申报原文（ID 列表 / 「无」+理由）进 evidence，
        // 同事务落库，供后台详情页核对；不动 release_flag 四态、不新增 header 列。
        recordEvent(h.getOrderNo(), DispatchEvent.EV_DOC_BACKFILL,
                DispatchHeader.ST_RUNNING, DispatchHeader.ST_VERIFYING,
                role.trim(), DispatchEvent.ACTOR_AI,
                decl.none() ? "提交验收时申报：无文档回填" : "提交验收时申报的文档回填",
                decl.raw(), now);

        DispatchItem it = newItem(h, role.trim(), DispatchItem.CMD_EXEC, true, concl, body,
                DispatchItem.ST_DONE);
        // 2026-11-19：进入待验收时给越哥发邮件。事务内只发事件，监听器 AFTER_COMMIT 才真发信
        // （回滚了不该发「待验收」邮件）；通知失败也不许影响这次状态转移。
        publishVerifying(h, concl, body, it, now);
        return Outcome.success("已提交验收（发版结论：" + releaseFlagLabel(flag) + "），等越哥判断。item "
                + it.getItemNo(), get(orderNo), it);
    }

    /**
     * 提交验收的发版结论校验（W-20261121-000018）：三选一 + 每态必须给的证据。
     *
     * <p>{@code flag} 已由调用方 {@link #normalizeReleaseFlag} 归一。返回 {@code null}=通过；
     * 否则返回<b>写明缺哪一项</b>的错误文案（调用方拼「已拒收，数据未改动」）。信号检测是宽松的
     * 关键词/版本号/hex-sha 匹配，只判断「有没有给」，不判断证据真伪 —— 真伪由后台核对（单子第 3 条）。
     */
    static String validateReleaseConclusion(String flag, String evidence) {
        boolean released = DispatchHeader.RF_RELEASED.equals(flag);
        boolean need = DispatchHeader.RF_NEED.equals(flag);
        boolean none = DispatchHeader.RF_NONE.equals(flag);
        if (!released && !need && !none) {
            String got = flag == null || flag.isEmpty() ? "(未填)" : flag;
            return "提交验收必须带发版结论（targetFlag）：三选一 RELEASED（已发版）/ NEED（需发版）"
                    + " / NONE（无需发版），收到「" + got + "」";
        }
        String ev = evidence == null ? "" : evidence.trim();
        String low = ev.toLowerCase(java.util.Locale.ROOT);
        if (released) {
            boolean commit = low.contains("commit") || ev.matches("(?s).*\\b[0-9a-fA-F]{7,40}\\b.*");
            boolean echo = low.contains("health") || low.contains("ping") || low.contains("线上")
                    || low.contains("回读") || low.contains("version") || ev.matches("(?s).*\\d+\\.\\d+.*");
            if (!commit || !echo) {
                return "发版结论=已发版（RELEASED）必须给两项证据：① commit sha ② 线上版本回读结果。缺："
                        + (!commit ? "① commit sha" : "") + (!commit && !echo ? "、" : "")
                        + (!echo ? "② 线上版本回读结果" : "");
            }
        } else if (need) {
            boolean version = ev.matches("(?s).*\\d+\\.\\d+.*");
            boolean step = containsAny(low, "发版", "部署", "发布", "上线", "步骤", "deploy",
                    "release", "mvn", "jar", "脚本", "先");
            if (!version || !step) {
                return "发版结论=需发版（NEED）必须给两项：① 目标版本号 ② 发版步骤。缺："
                        + (!version ? "① 目标版本号" : "") + (!version && !step ? "、" : "")
                        + (!step ? "② 发版步骤" : "");
            }
        } else {
            if (ev.length() < 4) {
                return "发版结论=无需发版（NONE）必须给理由（如：纯文档 / 纯配置 / 纯前端无版本号）";
            }
        }
        return null;
    }

    // ==================== 文档回填申报（W-20261126-000004）====================

    /** 交卷正文里的一段「文档回填：...」申报。raw 是整行原文，落事件 evidence 供后台核对。 */
    public record DocBackfillDecl(boolean none, List<Long> docIds, String reason, String raw, String error) {
    }

    /** 文档 ID 抽取：# 前缀可有，中英文逗号/空格分隔统一靠「抓数字」。 */
    private static final Pattern DOC_BACKFILL_ID = Pattern.compile("#?(\\d+)");

    /**
     * 从交卷正文解析「文档回填：」申报行。返回 null=没有申报行（调用方拒收）；
     * 返回对象带 error=格式不对（「无」理由不足 / ID 解析不出）。
     * 只认显式前缀，不做「正文里出现『文档』二字」的宽匹配。
     */
    static DocBackfillDecl parseDocBackfill(String content) {
        if (content == null || content.isBlank()) return null;
        for (String line : content.split("[\\r\\n]+")) {
            String s = line.strip();
            String prefix = null;
            if (s.startsWith("文档回填：")) prefix = "文档回填：";
            else if (s.startsWith("文档回填:")) prefix = "文档回填:";
            if (prefix == null) continue;
            String rest = s.substring(prefix.length()).strip();
            if (rest.isEmpty()) {
                return new DocBackfillDecl(false, List.of(), null, s,
                        "文档回填申报为空：写「文档回填：#3526,#3554」或「文档回填：无 —— 理由」");
            }
            // 「无」分支：理由 ≥4 字，口径同 NONE 发版理由
            if (rest.startsWith("无")) {
                String reason = rest.substring(1).strip();
                String seps = " -—－=:：，,、\t";
                int cut = 0;
                while (cut < reason.length() && seps.indexOf(reason.charAt(cut)) >= 0) cut++;
                reason = reason.substring(cut).strip();
                if (reason.length() < 4) {
                    return new DocBackfillDecl(true, List.of(), reason, s,
                            "「文档回填：无」必须给理由（≥4 字），如「无 —— 本轮只读核查，未改动任何文档」");
                }
                return new DocBackfillDecl(true, List.of(), reason, s, null);
            }
            // ID 列表分支
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            Matcher m = DOC_BACKFILL_ID.matcher(rest);
            while (m.find()) {
                try { ids.add(Long.valueOf(m.group(1))); } catch (NumberFormatException ignored) { }
            }
            if (ids.isEmpty()) {
                return new DocBackfillDecl(false, List.of(), null, s,
                        "文档回填的 ID 解析不出：写「文档回填：#3526,#3554」（# 可有，中英文逗号/空格分隔）");
            }
            return new DocBackfillDecl(false, new ArrayList<>(ids), null, s, null);
        }
        return null;
    }

    /**
     * 服务端核对申报的文档：每篇的 last_verified_at 必须晚于本单接单时间 accepted_at。
     * 文档不存在、验证时间缺失或太早 → 返回逐条列明的错误文案；通过返回 null。
     * 「无 —— 理由」只留痕不查库。
     */
    private String verifyDocBackfill(DocBackfillDecl decl, DispatchHeader h) {
        if (decl.none()) return null;
        if (docMapper == null) return "文档回填核对服务当前不可用（文档查询未注入），请稍后重试";
        LocalDateTime accepted = h.getAcceptedAt();
        if (accepted == null) return "本单没有接单时间（accepted_at），无法核对文档回填的验证时间";
        List<String> bad = new ArrayList<>();
        for (Long id : decl.docIds()) {
            Doc doc = docMapper.selectById(id);
            if (doc == null) {
                bad.add("#" + id + "（库里查不到这篇文档）");
                continue;
            }
            LocalDateTime verified = doc.getLastVerifiedAt();
            if (verified == null || !verified.isAfter(accepted)) {
                bad.add("#" + id + "《" + doc.getTitle() + "》验证时间 " + stampOf(verified)
                        + "，不晚于本单接单时间 " + stampOf(accepted));
            }
        }
        if (bad.isEmpty()) return null;
        return "文档回填申报没通过服务端核对（验证时间必须晚于本单接单时间）：\n  - "
                + String.join("\n  - ", bad)
                + "\n请回填这些文档（刷新验证时间）后重新交卷，或改申报为「文档回填：无 —— 理由」。";
    }

    /** 时间展示：JDBC 的空格分隔与 LocalDateTime 的 T 分隔都统一成空格，null 明说未记录。 */
    private static String stampOf(LocalDateTime t) {
        return t == null ? "（未记录）" : t.toString().replace('T', ' ');
    }

    /**
     * 只读：取该单最近一条文档回填申报原文（供后台详情页展示）。没有事件返回 null。
     * 事件表为 null（手工构造的单测）时安静返回 null。
     */
    public DispatchEvent latestDocBackfill(String orderNo) {
        if (eventMapper == null || orderNo == null) return null;
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DispatchEvent> q =
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
        q.eq("order_no", orderNo).eq("event_type", DispatchEvent.EV_DOC_BACKFILL)
                .orderByDesc("created_at").orderByDesc("id").last("LIMIT 1");
        return eventMapper.selectOne(q);
    }

    private static boolean containsAny(String low, String... tokens) {
        for (String t : tokens) if (low.contains(t)) return true;
        return false;
    }

    /**
     * 发「待验收」事件。异常一律吞掉 —— 通知是纯副作用，不能拖垮状态转移（AGENTS.md 第 2 章）。
     * {@code events} 为空（手工构造的单测）时安静跳过。
     */
    private void publishVerifying(DispatchHeader h, String conclusion, String content,
                                  DispatchItem it, LocalDateTime at) {
        if (events == null) {
            return;
        }
        try {
            events.publishEvent(new com.exphub.notify.DispatchVerifyingEvent(
                    h.getOrderNo(), h.getTitle(), h.getAssignee(), h.getAccepter(),
                    conclusion, content, it == null ? null : it.getItemNo(), at));
        } catch (Exception e) {
            log.warn("派单 {} 的验收事件发布失败，已忽略：{}", h.getOrderNo(), e.getClass().getSimpleName());
        }
    }

    /**
     * 终止本轮：item 终止（不唤醒大模型），header 同时进 CONFIRMING 等通知。
     *
     * <p>越哥 2026-11-16 定：「item 的终止只是不要有下一步的操作了，等待通知」。
     * 所以终止之后 header 必须离开 RUNNING，否则球在哨兵手里却禁止动作，单子悬死。
     */
    @Transactional
    public Outcome terminate(String orderNo, String role, String reason, String apiKey) {
        role = canonicalRole(role);
        DispatchHeader h = getForApi(orderNo, apiKey);
        Outcome guard = guardAssigneeAndStatus(h, role, DispatchHeader.ST_RUNNING, "终止本轮");
        if (guard != null) return guard;

        DispatchItem open = closeOpenItem(h, role, reason == null ? "本轮终止" : reason, DispatchItem.ST_DONE);

        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_RUNNING)
                .set("status", DispatchHeader.ST_CONFIRMING)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，终止未生效，请重新查一次。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_TERMINATE, DispatchHeader.ST_RUNNING,
                DispatchHeader.ST_CONFIRMING, role.trim(), DispatchEvent.ACTOR_AI, reason, now);

        DispatchItem it = newItem(h, role.trim(), DispatchItem.CMD_TERMINATE, true,
                "已终止本轮", reason == null ? "" : reason, DispatchItem.ST_DONE);
        return Outcome.success("本轮已终止，header 已进「待确认」等通知（单子没有结束）。item " + it.getItemNo(),
                get(orderNo), it);
    }

    // ==================== 发版标记 release_flag（W-20261121-000014，与九态状态机正交）====================

    /** release_flag 四态归一：null/空白统一成空串（= 未标记），其余 trim + 大写。 */
    public static String normalizeReleaseFlag(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.trim().toUpperCase(java.util.Locale.ROOT);
    }

    /** 四态中文标签：列表/回执/详情共用一处，避免各端文案漂移。 */
    public static String releaseFlagLabel(String raw) {
        String f = normalizeReleaseFlag(raw);
        return switch (f) {
            case DispatchHeader.RF_NEED -> "需发版";
            case DispatchHeader.RF_RELEASED -> "已发版";
            case DispatchHeader.RF_NONE -> "无需发版";
            default -> "未标记";
        };
    }

    /**
     * 后台列表发版单元格文案（W-20261121-000018）：未标记显式标「未标记 · 待补」，不留空白。
     * 与 {@link #releaseFlagLabel} 分开 —— 详情/回执仍用短标签，只有列表要提醒补标。
     */
    public static String releaseFlagCellLabel(String raw) {
        String label = releaseFlagLabel(raw);
        return "未标记".equals(label) ? "未标记 · 待补" : label;
    }

    /**
     * 后台待验收列表「怎么验」文案（W-20261121-000018）：按发版态告诉越哥下一步怎么核对，
     * 与 {@link #releaseFlagLabel} 同源同参，PC / 手机两端模板都调这一个方法。
     */
    public static String releaseVerifyHint(String raw) {
        return switch (normalizeReleaseFlag(raw)) {
            case DispatchHeader.RF_RELEASED -> "核对线上版本号是否等于标记版本";
            case DispatchHeader.RF_NEED -> "先发版再验";
            case DispatchHeader.RF_NONE -> "验改动本身（代码 / 配置 / 文档）";
            default -> "未标记 · 先补发版结论再验";
        };
    }

    /**
     * AI 侧写发版标记：NEED / NONE 照旧；RELEASED 必须带发版证据（evidence）。
     *
     * <p><b>权限分离硬闸门</b>（W-20261121-000014 立，W-20261121-000017 修正）：红线从
     * 「AI 一律不许记录已发版」调整为「AI 不许<em>没证据</em>地宣布发版完成」——哨兵已发版、
     * 阁主验收时握着 commit sha 和线上版本回读，就该能标 RELEASED。所以白名单放开 RELEASED，
     * 但 evidence 空/纯空白一律明拒（错误里回显收到什么，不静默修正），证据原文随事件落库供后台核对。
     * 目标态白名单 + 证据门槛都在 Service 层强制，不靠调用方自觉，也不接受枚举外的值。
     */
    @Transactional
    public Outcome markReleaseFlagAi(String orderNo, String targetFlag, String reason,
                                     String evidence, String role, String apiKey) {
        String flag = normalizeReleaseFlag(targetFlag);
        boolean allowed = DispatchHeader.RF_NEED.equals(flag)
                || DispatchHeader.RF_NONE.equals(flag)
                || DispatchHeader.RF_RELEASED.equals(flag);
        if (!allowed) {
            String got = targetFlag == null ? "(null)" : targetFlag;
            return Outcome.fail("发版标记只能是 NEED（需发版）/ NONE（无需发版）/ RELEASED（已发版），收到「"
                    + got + "」已拒绝。");
        }
        // RELEASED 是硬门槛：证据空/纯空白一律拒，不许空口宣布发版完成（数据一行不动）
        if (DispatchHeader.RF_RELEASED.equals(flag) && (evidence == null || evidence.isBlank())) {
            return Outcome.fail("标已发版（RELEASED）必须提供发版证据（evidence）："
                    + "如 commit sha / 线上版本回读 / health UP。空证据已拒绝，数据未改动。");
        }
        role = canonicalRole(role);
        if (role == null || role.isBlank()) return Outcome.fail("无法确定你是谁（角色头未配置？）。");
        DispatchHeader h = getForApi(orderNo, apiKey);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo + "（或不属于你）。");
        return applyReleaseFlag(h, flag, reason, evidence, role.trim(), DispatchEvent.ACTOR_AI);
    }

    /**
     * 后台侧写发版标记（越哥）：四态都能写，含 RELEASED 与清空回未标记。
     *
     * <p>只由后台 Controller 调，没有 MCP 入口 —— 与审核/验收同一套物理隔离。
     * 标错了要能救，所以允许越哥手工改回 NONE / 未标记。
     */
    @Transactional
    public Outcome markReleaseFlagHuman(String orderNo, String targetFlag, String reason) {
        return markReleaseFlagHuman(orderNo, targetFlag, reason, null);
    }

    /** 后台写入口带证据版（W-20261121-000017）：越哥手工标 RELEASED 可填证据，救回 NONE / 未标记一般不需要。 */
    @Transactional
    public Outcome markReleaseFlagHuman(String orderNo, String targetFlag, String reason, String evidence) {
        String flag = normalizeReleaseFlag(targetFlag);
        boolean allowed = flag.isEmpty()
                || DispatchHeader.RF_NEED.equals(flag)
                || DispatchHeader.RF_RELEASED.equals(flag)
                || DispatchHeader.RF_NONE.equals(flag);
        if (!allowed) {
            String got = targetFlag == null ? "(null)" : targetFlag;
            return Outcome.fail("发版标记只能是 未标记 / NEED / RELEASED / NONE，收到「" + got + "」已拒绝。");
        }
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo + "。");
        return applyReleaseFlag(h, flag, reason, evidence, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN);
    }

    /** 两个写入口共用的落地：同事务写 header + 一条 RELEASE_FLAG 事件（含证据原文）。 */
    private Outcome applyReleaseFlag(DispatchHeader h, String flag, String reason, String evidence,
                                     String actor, String actorType) {
        String old = normalizeReleaseFlag(h.getReleaseFlag());
        LocalDateTime now = LocalDateTime.now();
        // 清空用 set(col,null)：MyBatis-Plus 默认忽略实体里的 null，UpdateWrapper.set 会显式写 NULL
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .set("release_flag", flag.isEmpty() ? null : flag)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("发版标记未生效，请刷新重试。");
        String note = (reason == null || reason.isBlank()) ? null
                : "发版标记 " + (old.isEmpty() ? "未标记" : old) + " → " + (flag.isEmpty() ? "未标记" : flag) + "；" + reason.trim();
        recordEvent(h.getOrderNo(), DispatchEvent.EV_RELEASE_FLAG,
                old.isEmpty() ? null : old, flag.isEmpty() ? null : flag,
                actor, actorType, note, evidence, now);
        log.info("DispatchService.releaseFlag: order={} {}→{} by {} ({}) evidence={}",
                h.getOrderNo(), old, flag, actor, actorType, evidence == null ? "-" : "yes");
        return Outcome.success("发版标记已由「" + releaseFlagLabel(old) + "」改为「" + releaseFlagLabel(flag)
                + "」。", get(h.getOrderNo()), null);
    }

    /**
     * 发版证据核对打回（W-20261121-000018 第 3 条）：核对方发现哨兵申报的 evidence 与
     * commit / 线上版本回读不一致时，把单子 VERIFYING → RUNNING 并写原因，球回哨兵重做。
     *
     * <p>与验收驳回 {@link #verifyReject} 的区别：这是针对「发版结论」的核对动作，走独立事件
     * {@link DispatchEvent#EV_RELEASE_RECHECK} 留痕，且<b>不静默改 release_flag 四态</b>（单子明确要求），
     * 标记本身保持原样，由哨兵重新提交验收时带正确证据覆盖。只由后台 Controller 调，没有 MCP 入口。
     */
    @Transactional
    public Outcome rejectReleaseEvidence(String orderNo, String reason) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo + "。");
        if (reason == null || reason.isBlank()) {
            return Outcome.fail("打回必须写原因：说明 evidence 哪里与 commit / 线上回读不一致，哨兵才知道怎么改。");
        }
        if (!DispatchHeader.ST_VERIFYING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus())
                    + "」，只有「待验收」的单能打回发版证据。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_VERIFYING)
                .set("status", DispatchHeader.ST_RUNNING)
                .set("verify_note", "发版证据核对打回：" + reason.trim())
                .set("verifier", HUMAN_OPERATOR)
                .set("verified_at", now)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，打回未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_RELEASE_RECHECK, DispatchHeader.ST_VERIFYING,
                DispatchHeader.ST_RUNNING, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, reason, now);
        DispatchItem it = newItem(h, HUMAN_OPERATOR, DispatchItem.CMD_EXEC, false,
                "发版证据核对打回", reason, DispatchItem.ST_RUNNING);
        return Outcome.success("已打回发版证据，球回到「" + h.getAssignee() + "」。item " + it.getItemNo(),
                get(orderNo), it);
    }

    /**
     * 只读：取该单最近一条发版证据原文（供后台详情页核对展示）。没有 RELEASE_FLAG 事件返回 null。
     * 事件表为 null（手工构造的单测）时安静返回 null。
     */
    public String latestReleaseEvidence(String orderNo) {
        if (eventMapper == null || orderNo == null) return null;
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DispatchEvent> q =
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
        q.eq("order_no", orderNo).eq("event_type", DispatchEvent.EV_RELEASE_FLAG)
                .isNotNull("evidence").orderByDesc("created_at").orderByDesc("id").last("LIMIT 1");
        DispatchEvent e = eventMapper.selectOne(q);
        return e == null ? null : e.getEvidence();
    }

    // ==================== 内部工具 ====================

    /** 认领类动作的统一前置校验：单存在、是指派给你、状态对。返回 null 表示通过。 */
    private Outcome guardAssigneeAndStatus(DispatchHeader h, String roleIn, String expectStatus, String action) {
        String role = canonicalRole(roleIn);
        if (h == null) return Outcome.fail("未找到该单号");
        if (role == null || role.isBlank()) return Outcome.fail("无法确定你是谁（角色头未配置？）");
        if (!role.trim().equals(h.getAssignee())) {
            return Outcome.fail("这张单指派给「" + h.getAssignee() + "」，不是你（" + role + "），不能" + action + "。");
        }
        if (!expectStatus.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，不能" + action + "。");
        }
        return null;
    }

    /**
     * 关掉当前还开着的 item（status=RUNNING）：标 DONE + finishedAt + 结论。
     * 没有开着的就跳过 —— 不报错，因为「没建过 item」是合法状态（比如后台直接改单）。
     */
    private DispatchItem closeOpenItem(DispatchHeader h, String role, String conclusion, String finalStatus) {
        DispatchItem open = itemMapper.selectOne(new QueryWrapper<DispatchItem>()
                .eq("header_id", h.getId())
                .eq("status", DispatchItem.ST_RUNNING)
                .orderByDesc("seq")
                .last("LIMIT 1"));
        if (open == null) return null;
        open.setStatus(finalStatus);
        open.setFinishedAt(LocalDateTime.now());
        // 2026-11-16 修：只在**原本没有结论**时补一句，不覆盖已有结论。
        // 之前无条件覆盖，导致「回复继续」建的那条 item（结论=继续执行）
        // 被下一轮 closeOpenItem 改写成「请求确认，本轮结束」—— 审计流水被篡改。
        boolean noConclusion = open.getConclusion() == null || open.getConclusion().isBlank();
        if (noConclusion && conclusion != null && !conclusion.isBlank()) {
            open.setConclusion(conclusion);
        }
        itemMapper.updateById(open);
        return open;
    }

    /** conclusion 列是 varchar(2000)，写超了 MySQL 直接报错；结论本来就该短，超长截断并留痕。 */
    private String clampConclusion(String conclusion) {
        String c = conclusion.trim();
        if (c.length() <= 1900) return c;
        log.warn("DispatchService: 结论 {} 字超过列宽，已截断到 1900 字（正文请放 content）", c.length());
        return c.substring(0, 1900) + "…（结论超长已截断，详细的请放内容）";
    }

    /** 为一单开新一轮 item，轮次 = 当前最大 seq + 1。 */
    private DispatchItem newItem(DispatchHeader h, String creator, String command,
                                 boolean replyRequired, String conclusion, String content,
                                 String initialStatus) {
        DispatchItem last = lastItem(h.getId());
        int seq = last == null || last.getSeq() == null ? 1 : last.getSeq() + 1;
        DispatchItem it = new DispatchItem();
        it.setHeaderId(h.getId());
        it.setOrderNo(h.getOrderNo());
        it.setItemNo(h.getOrderNo() + "-" + String.format("%02d", seq));
        it.setSeq(seq);
        it.setCreator(creator);
        it.setCreatedAt(LocalDateTime.now());
        it.setCommand(command);
        it.setStatus(initialStatus);
        it.setReplyRequired(replyRequired);
        it.setConclusion(conclusion);
        it.setContent(content);
        itemMapper.insert(it);
        return it;
    }

    /**
     * 追加一条操作流水，必须与状态 UPDATE 在**同一事务**里（调用方都标了 @Transactional）。
     *
     * <p><b>为什么不 try-catch 吞掉</b>：事件是审计事实，不是「邮件通知」那种可降级的副作用。
     * 派单明确要「状态变了事件没写、或事件写了状态没变」都不允许 —— 所以事件写失败必须让事务回滚，
     * 与状态变更要么全成、要么全不成（这点和 {@link #publishVerifying} 的邮件恰好相反）。
     *
     * <p>eventMapper 为 null（手工构造、没注入的单测）时安静跳过 —— 不影响既有只测状态转移的单测。
     */
    private void recordEvent(String orderNo, String eventType, String fromStatus, String toStatus,
                             String actor, String actorType, String note, LocalDateTime at) {
        recordEvent(orderNo, eventType, fromStatus, toStatus, actor, actorType, note, null, at);
    }

    /** 带发版证据的事件写入（W-20261121-000017）：只有 RELEASE_FLAG 事件传非 null 的 evidence。 */
    private void recordEvent(String orderNo, String eventType, String fromStatus, String toStatus,
                             String actor, String actorType, String note, String evidence, LocalDateTime at) {
        if (eventMapper == null) return;
        DispatchEvent e = new DispatchEvent();
        e.setOrderNo(orderNo);
        e.setEventType(eventType);
        e.setFromStatus(fromStatus);
        e.setToStatus(toStatus);
        e.setActor(actor);
        e.setActorType(actorType);
        e.setNote(note == null || note.isBlank() ? null : note);
        e.setEvidence(evidence == null || evidence.isBlank() ? null : evidence.trim());
        e.setCreatedAt(at == null ? LocalDateTime.now() : at);
        eventMapper.insert(e);
    }

    /** 「待确认」时球在谁手里：人工单给越哥，AI 单给创建人（阁主）。 */
    public String ballOwnerLabel(DispatchHeader h) {
        if (DispatchHeader.ORIGIN_HUMAN.equals(h.getOrigin())) return "越哥";
        return h.getCreator();
    }

    public static String statusLabel(String code) {
        if (code == null) return "未知";
        return switch (code) {
            case DispatchHeader.ST_DRAFT -> "草稿";
            case DispatchHeader.ST_REVIEWING -> "待审核";
            case DispatchHeader.ST_READY -> "待接单";
            case DispatchHeader.ST_RUNNING -> "进行中";
            case DispatchHeader.ST_CONFIRMING -> "待确认";
            case DispatchHeader.ST_VERIFYING -> "待验收";
            case DispatchHeader.ST_DONE -> "完成";
            case DispatchHeader.ST_CANCELLED -> "取消";
            default -> code;
        };
    }

    // ==================== 后台动作（只有越哥，只走网页，不做 MCP 入口）====================

    /**
     * 后台操作人固定记为「越哥」。
     *
     * <p>系统里只有一个人用后台（越哥 2026-11-16 明确：「这个系统中使用的人类只有我一个」）。
     * 不取 Spring Security 的登录名，那个是 admin，写进业务表反而对不上。
     */
    public static final String HUMAN_OPERATOR = "越哥";

    /** 全局设置键：自动审核开关。值 "1" = 开，"0" / 行缺失 = 关（默认关，不误伤老流程）。 */
    public static final String SETTING_AUTO_APPROVE = "auto_approve";
    /** 自动审核时写进 reviewer 的标识 —— 明示「不是越哥本人逐单点的」，便于审计。 */
    public static final String AUTO_REVIEWER = "自动审核";

    /**
     * 后台建单时可选的被指派对象（哨兵）。
     *
     * <p>不含「阁主」：阁主是 AI 单的创建方/答复方，不是干活的哨兵。
     * 新增角色要同时改 {@link #ROLE_ALIASES} 和这里，否则要么建不了单、要么认领匹配不上。
     */
    public static final List<String> ASSIGNABLE_ROLES = List.of(
            "白泽", "烛龙", "貔貅", "睚眦", "麒麟", "凤凰",
            "重明鸟", "九尾狐", "帝江", "穷奇", "陆吾", "饕餮", "应龙", "蛟龙", "夫诸", "朏朏");

    /**
     * 审核通过：REVIEWING → READY。
     *
     * <p><b>这是 AI 建单唯一的出口</b>，只由后台网页调用 —— MCP 里没有这个动作，
     * 所以 AI 物理上没法自己批自己。
     */
    @Transactional
    public Outcome approve(String orderNo, String note) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!DispatchHeader.ST_REVIEWING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待审核」能审。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_REVIEWING)
                .set("status", DispatchHeader.ST_READY)
                .set("reviewer", HUMAN_OPERATOR)
                .set("reviewed_at", now)
                .set("updated_at", now)
                .set("remark", note == null || note.isBlank() ? h.getRemark() : note));
        if (rows == 0) return Outcome.fail("状态已变化，审核未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_REVIEW_PASS, DispatchHeader.ST_REVIEWING,
                DispatchHeader.ST_READY, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, note, now);
        log.info("DispatchService.approve: order={} 已审核通过 → READY", orderNo);
        return Outcome.success("已审核通过，单子进入「待接单」，哨兵可以接了。", get(orderNo), null);
    }

    /**
     * 自动审核开关当前是否开启（W-20261126-000003）。
     * 读不到配置（升级空窗 / 单测手工构造没注入 mapper）一律按「关闭」处理 ——
     * 绝不能把「不知道」当成「开启」，否则会在没人授权的情况下跳过人工审核闸门。
     */
    public boolean isAutoApprove() {
        if (settingMapper == null) return false;
        com.exphub.entity.DispatchSetting s = settingMapper.selectById(SETTING_AUTO_APPROVE);
        return s != null && "1".equals(s.getSettingValue());
    }

    /**
     * 切换自动审核开关。只有后台网页这一条写入口，MCP 侧没有任何开关动作。
     * 行不存在就插入（升级空窗兜底），存在就只改 setting_value / updated_at。
     */
    public Outcome setAutoApprove(boolean enabled) {
        if (settingMapper == null) {
            return Outcome.fail("派单设置不可用，无法切换自动审核开关");
        }
        String val = enabled ? "1" : "0";
        LocalDateTime now = LocalDateTime.now();
        int rows = settingMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.exphub.entity.DispatchSetting>()
                .eq("setting_key", SETTING_AUTO_APPROVE)
                .set("setting_value", val)
                .set("updated_at", now));
        if (rows == 0) {
            com.exphub.entity.DispatchSetting s = new com.exphub.entity.DispatchSetting();
            s.setSettingKey(SETTING_AUTO_APPROVE);
            s.setSettingValue(val);
            s.setUpdatedAt(now);
            settingMapper.insert(s);
        }
        return Outcome.success(enabled
                ? "已开启自动审核：之后新建的单直接进入「待接单」，无需人工审核"
                : "已关闭自动审核：之后新建的单进入「待审核」，需人工点通过", null, null);
    }

    /** 审核驳回：REVIEWING → CANCELLED。要重提就新建一张，不要在旧单上改 —— 审核绑的是当时那份内容。 */
    @Transactional
    public Outcome rejectReview(String orderNo, String reason) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!DispatchHeader.ST_REVIEWING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待审核」能驳回。");
        }
        String why = (reason == null || reason.isBlank()) ? "审核未通过（未填原因）" : reason;
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_REVIEWING)
                .set("status", DispatchHeader.ST_CANCELLED)
                .set("reviewer", HUMAN_OPERATOR)
                .set("reviewed_at", now)
                .set("cancel_reason", "审核驳回：" + why)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，驳回未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_REVIEW_REJECT, DispatchHeader.ST_REVIEWING,
                DispatchHeader.ST_CANCELLED, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, why, now);
        return Outcome.success("已驳回，单子已取消。要重提请新建一张。", get(orderNo), null);
    }

    /** 验收通过：VERIFYING → DONE。终态，后面没有动作了。 */
    @Transactional
    public Outcome verifyPass(String orderNo, String note) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!DispatchHeader.ST_VERIFYING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待验收」能验。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_VERIFYING)
                .set("status", DispatchHeader.ST_DONE)
                .set("verifier", HUMAN_OPERATOR)
                .set("verified_at", now)
                .set("verify_note", note == null || note.isBlank() ? "验收通过" : note)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，验收未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_ACCEPT_PASS, DispatchHeader.ST_VERIFYING,
                DispatchHeader.ST_DONE, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, note, now);
        closeOpenItem(h, HUMAN_OPERATOR, "验收通过", DispatchItem.ST_DONE);
        rememberProjectVersion(h);
        log.info("DispatchService.verifyPass: order={} 验收通过 → DONE", orderNo);
        return Outcome.success("验收通过，单子已完成。", get(orderNo), null);
    }

    /**
     * 发版单验收通过后，把这一版记成项目当前版本（只升不降）。
     *
     * <p>为什么在「验收通过」而不是「提交验收」：提交验收只是哨兵说做完了，
     * 越哥点通过才是这版真的上线定稿。提前回写会让下一张单基于一个还没上线的号取号。
     *
     * <p>异常一律吞掉：项目版本更新是附带动作，不能因为写它失败就把验收本身回滚。
     * 失败的后果只是下一张单少一个基准，比「验收点不动」轻得多。
     */
    private void rememberProjectVersion(DispatchHeader h) {
        if (projectMapper == null || h == null) return;
        if (h.getProjectId() == null) return;
        if (h.getVersion() == null || h.getVersion().isBlank()) return;
        try {
            com.exphub.entity.Project p = projectMapper.selectById(h.getProjectId());
            if (p == null) return;
            if (p.getCurrentVersion() != null && !p.getCurrentVersion().isBlank()
                    && compareVersions(h.getVersion(), p.getCurrentVersion()) <= 0) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            projectMapper.update(null, new UpdateWrapper<com.exphub.entity.Project>()
                    .eq("id", p.getId())
                    .set("current_version", h.getVersion().trim())
                    .set("current_version_updated_at", now)
                    .set("current_version_source", "派单 " + h.getOrderNo() + " 验收通过")
                    .set("updated_at", now));
            log.info("DispatchService.rememberProjectVersion: project={} current_version={}（来自 {}）",
                    p.getId(), h.getVersion(), h.getOrderNo());
        } catch (Exception e) {
            log.warn("DispatchService.rememberProjectVersion: order={} 回写项目版本失败，已忽略：{}",
                    h.getOrderNo(), e.getClass().getSimpleName());
        }
    }

    /**
     * 验收驳回：VERIFYING → RUNNING，**必须填理由**（哨兵照它改）。
     *
     * <p>驳回要建一条 item：这是一次传球，球回到哨兵手上，它得知道这一轮要干什么。
     */
    @Transactional
    public Outcome verifyReject(String orderNo, String reason) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (reason == null || reason.isBlank()) {
            return Outcome.fail("驳回必须写理由，否则哨兵不知道要改什么。");
        }
        if (!DispatchHeader.ST_VERIFYING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待验收」能驳回。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_VERIFYING)
                .set("status", DispatchHeader.ST_RUNNING)
                .set("verifier", HUMAN_OPERATOR)
                .set("verified_at", now)
                .set("verify_note", reason)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，驳回未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_ACCEPT_REJECT, DispatchHeader.ST_VERIFYING,
                DispatchHeader.ST_RUNNING, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, reason, now);

        DispatchItem it = newItem(h, HUMAN_OPERATOR, DispatchItem.CMD_EXEC, false,
                "验收驳回", reason, DispatchItem.ST_RUNNING);
        return Outcome.success("已驳回，球回到「" + h.getAssignee() + "」。item " + it.getItemNo(), get(orderNo), it);
    }

    /** 取消整单：任意非终态 → CANCELLED。和 item 终止不是一回事，这里是整单结束。 */
    @Transactional
    public Outcome cancel(String orderNo, String reason) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!LIVE_STATUSES.contains(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，已经是终态，不能再取消。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .in("status", LIVE_STATUSES)
                .set("status", DispatchHeader.ST_CANCELLED)
                .set("cancel_reason", (reason == null || reason.isBlank()) ? "人工取消" : reason)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，取消失未生效，请刷新重试。");
        String cancelNote = (reason == null || reason.isBlank()) ? "人工取消" : reason;
        recordEvent(h.getOrderNo(), DispatchEvent.EV_CANCEL, h.getStatus(),
                DispatchHeader.ST_CANCELLED, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, cancelNote, now);
        closeOpenItem(h, HUMAN_OPERATOR, "整单取消", DispatchItem.ST_ERROR);
        log.info("DispatchService.cancel: order={} 已取消", orderNo);
        return Outcome.success("整单已取消，后面没有任何动作了。", get(orderNo), null);
    }

    /**
     * 人工单在「待确认」时的回复（越哥本人在后台点）。
     *
     * <p>与 MCP 的 {@link #reply} 对称，但**不校验 actor** —— 这个入口只有后台能调，
     * 而 MCP 那条对人工单是明确拒的。
     */
    @Transactional
    public Outcome humanReply(String orderNo, String text) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!DispatchHeader.ST_CONFIRMING.equals(h.getStatus())) {
            return Outcome.fail("当前状态是「" + statusLabel(h.getStatus()) + "」，只有「待确认」能回复。");
        }
        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_CONFIRMING)
                .set("status", DispatchHeader.ST_RUNNING)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化，回复未生效，请刷新重试。");
        recordEvent(h.getOrderNo(), DispatchEvent.EV_REPLY, DispatchHeader.ST_CONFIRMING,
                DispatchHeader.ST_RUNNING, HUMAN_OPERATOR, DispatchEvent.ACTOR_HUMAN, text, now);

        DispatchItem it = newItem(h, HUMAN_OPERATOR, DispatchItem.CMD_EXEC, false, "继续执行",
                text == null ? "" : text, DispatchItem.ST_RUNNING);
        return Outcome.success("已回复并继续执行，球回到「" + h.getAssignee() + "」。item " + it.getItemNo(),
                get(orderNo), it);
    }

    /**
     * 发版版本号的推算依据。**结果和依据必须一起返回**，否则「1.0.3 是怎么算出来的」
     * 只能事后查库反推（W-20261119-000006 就是这么一路错到发版前才被发现）。
     *
     * <p>{@code value} 为空表示**算不出来**，{@code problem} 写明为什么、下一步怎么办。
     * 调用方必须把这个 problem 原样告诉人，不许自己补一个 1.0.0 兜底。
     */
    public record VersionBasis(String value, String basis, String problem) {
        public boolean ok() { return value != null && !value.isBlank() && problem == null; }
        /** 回执/页面用的一行话。 */
        public String oneLine() {
            return ok() ? "基准：" + basis + " → " + value : "无法自动取号：" + problem;
        }
    }

    /**
     * 猜一个版本号：基准（项目当前版本 / 项目历史发版单里数值最大的）末尾数字 +1。
     *
     * <p><b>为什么基准不再取「最近一张」</b>（2026-11-19 W-20261119-000008）：
     * 「最近」是按 id 排的，而历史单里的版本号本身可能是错的。
     * 忆阁项目的派单号段一路从 1.0.0 自我繁殖到 1.0.3，而线上实际是 3.4.x ——
     * 于是每新建一张单，都把错号再往前推一格。按 id 取最近 = 把错误当基准。
     *
     * <p><b>为什么还要项目当前版本</b>：历史发版单可能全都错，或者压根没有带版本的单。
     * 这时只能由项目维护一个真实基准（发版单验收通过会自动回写，后台也可手填）。
     * 两者都没有就**明确报错要求手填**，绝不静默给 1.0.0。
     *
     * <p><b>为什么不再「项目为空退到全局」</b>：全局最大版本是别的项目的号段
     * （exphub 的 2.5.x 与忆阁的 3.4.x 混在一起），拿它给没有项目的单取号
     * 只会制造下一个 1.0.3。没有项目就没有基准，必须手填。
     */
    public VersionBasis suggestVersionInfo(Long projectId) {
        if (projectId == null) {
            return new VersionBasis(null, null,
                    "没有指定项目，无法确定版本号基准。请先选项目（MCP 传 projectId / 后台选项目），或手填版本号。");
        }
        com.exphub.entity.Project p = projectMapper == null ? null : projectMapper.selectById(projectId);
        if (p == null) {
            return new VersionBasis(null, null,
                    "项目 #" + projectId + " 不存在，无法确定版本号基准。请确认 projectId，或手填版本号。");
        }

        String best = null;
        String basis = null;
        // ① 项目当前版本（真实基准）
        if (p.getCurrentVersion() != null && !p.getCurrentVersion().isBlank()) {
            best = p.getCurrentVersion().trim();
            basis = "项目「" + p.getName() + "」当前版本 " + best;
        }
        // ② 项目历史发版单里数值最大的一张（不是 id 最大）
        DispatchHeader maxOrder = maxVersionedOrder(projectId);
        if (maxOrder != null && !maxOrder.getVersion().isBlank()
                && (best == null || compareVersions(maxOrder.getVersion(), best) > 0)) {
            best = maxOrder.getVersion().trim();
            basis = "项目「" + p.getName() + "」历史发版单 " + maxOrder.getOrderNo() + " = " + best;
        }

        if (best == null) {
            return new VersionBasis(null, null,
                    "项目「" + p.getName() + "」还没有当前版本，也没有带版本号的历史发版单。"
                    + "请先在项目页填「当前版本」，或手填版本号。");
        }
        String next = bumpTail(best);
        return new VersionBasis(next, basis + "（末尾 +1）", null);
    }

    /**
     * 兼容旧调用：只要字符串（模板 placeholder）。算不出来时返回空串 ——
     * 页面必须同时说明「无基准，必须手填」，不能拿空串当 1.0.0。
     */
    public String suggestVersion(Long projectId) {
        VersionBasis b = suggestVersionInfo(projectId);
        return b.ok() ? b.value() : "";
    }

    /** 该项目所有带版本号的历史单里，版本数值最大的那张（同值取 id 大的）。 */
    private DispatchHeader maxVersionedOrder(Long projectId) {
        QueryWrapper<DispatchHeader> q = new QueryWrapper<DispatchHeader>()
                .select("id", "order_no", "version", "created_at")
                .isNotNull("version").ne("version", "");
        if (projectId != null) q.eq("project_id", projectId);
        List<DispatchHeader> rows = headerMapper.selectList(q);
        DispatchHeader best = null;
        for (DispatchHeader r : rows) {
            if (r.getVersion() == null || r.getVersion().isBlank()) continue;
            if (best == null
                    || compareVersions(r.getVersion(), best.getVersion()) > 0
                    || (compareVersions(r.getVersion(), best.getVersion()) == 0
                        && (r.getId() == null ? -1 : r.getId()) > (best.getId() == null ? -1 : best.getId()))) {
                best = r;
            }
        }
        return best;
    }

    /**
     * 按数字段比较版本号：1.0.10 &gt; 1.0.9、3.4.98 &gt; 3.4.64、v2 &gt; v1。
     *
     * <p>纯字符串比较会把 1.0.10 排到 1.0.9 前面（'1' &lt; '9'），
     * 取「最大历史版本」时会退回到更旧的号上 —— 这是取号的另一半根因。
     * 数字段用 BigInteger 比，多余段按 0 补（3.4 与 3.4.0 相等）。
     */
    public static int compareVersions(String a, String b) {
        java.util.List<java.math.BigInteger> pa = versionSegments(a);
        java.util.List<java.math.BigInteger> pb = versionSegments(b);
        int n = Math.max(pa.size(), pb.size());
        for (int i = 0; i < n; i++) {
            java.math.BigInteger x = i < pa.size() ? pa.get(i) : java.math.BigInteger.ZERO;
            java.math.BigInteger y = i < pb.size() ? pb.get(i) : java.math.BigInteger.ZERO;
            int c = x.compareTo(y);
            if (c != 0) return c;
        }
        return 0;
    }

    private static java.util.List<java.math.BigInteger> versionSegments(String v) {
        java.util.List<java.math.BigInteger> out = new java.util.ArrayList<>();
        if (v == null || v.isBlank()) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+").matcher(v);
        while (m.find()) out.add(new java.math.BigInteger(m.group()));
        return out;
    }

    /**
     * 把版本号末尾那段连续数字 +1，前面原样保留。
     *
     * <p>2.5.6 → 2.5.7、3.4.51 → 3.4.52、v1 → v2；末尾不是数字就补一个 {@code .1}。
     * 前导零保留位数（01 → 02），避免把 01 变成 2 这种跳格式。
     */
    public static String bumpTail(String v) {
        if (v == null || v.isBlank()) return "1.0.0";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*?)(\\d+)$").matcher(v.trim());
        if (m.matches()) {
            String head = m.group(1);
            String num = m.group(2);
            java.math.BigInteger n = new java.math.BigInteger(num).add(java.math.BigInteger.ONE);
            String out = n.toString();
            if (num.startsWith("0") && out.length() < num.length()) {
                out = "0".repeat(num.length() - out.length()) + out;
            }
            return head + out;
        }
        return v.trim() + ".1";
    }

    /**
     * 待审核时改授权位 / 版本号（越哥 2026-11-16：「授权位在待审核的时候我可以修改，这一点很重要」）。
     *
     * <p><b>只有 REVIEWING 能改</b>。一旦审核通过进了 READY，授权位重新锁死 ——
     * 否则 AI 可以在执行途中想办法让人「顺手改一下」，那就等于授权位可动态扩权。
     *
     * <p>改动本身就是审核动作的一部分，不额外触发退回：这一步本来就发生在审核之前。
     */
    @Transactional
    public Outcome updateAuths(String orderNo, java.util.Map<String, Boolean> auths, String version) {
        DispatchHeader h = get(orderNo);
        if (h == null) return Outcome.fail("未找到单号 " + orderNo);
        if (!DispatchHeader.ST_REVIEWING.equals(h.getStatus())) {
            return Outcome.fail("只有「待审核」能改授权位。当前状态是「" + statusLabel(h.getStatus())
                    + "」—— 审核通过后就锁死了，真要加权限得取消重开。");
        }
        java.util.Map<String, Boolean> a = auths == null ? java.util.Map.of() : auths;
        boolean willRelease = Boolean.TRUE.equals(a.get("release"));
        String v = null;
        String vb = null;
        if (willRelease) {
            if (version != null && !version.isBlank()) {
                v = version.trim();
                vb = "手动指定";
            } else {
                VersionBasis b = suggestVersionInfo(h.getProjectId());
                if (!b.ok()) {
                    return Outcome.fail("勾了发版但没填版本号，且无法自动推算：" + b.problem()
                            + "（不会静默按 1.0.0 兜底）");
                }
                v = b.value();
                vb = b.basis();
            }
        }

        LocalDateTime now = LocalDateTime.now();
        int rows = headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", h.getOrderNo())
                .eq("status", DispatchHeader.ST_REVIEWING)
                .set("auth_modify_code", flag(a, "modifyCode"))
                .set("auth_commit", flag(a, "commit"))
                .set("auth_push", flag(a, "push"))
                .set("auth_release", flag(a, "release"))
                .set("auth_data_write", flag(a, "dataWrite"))
                .set("auth_migration", flag(a, "migration"))
                .set("auth_credential", flag(a, "credential"))
                .set("auth_prod_config", flag(a, "prodConfig"))
                .set("auth_security_group", flag(a, "securityGroup"))
                .set("auth_firewall", flag(a, "firewall"))
                .set("auth_spend", flag(a, "spend"))
                .set("version", willRelease ? v : null)
                .set("version_basis", willRelease ? vb : null)
                .set("updated_at", now));
        if (rows == 0) return Outcome.fail("状态已变化（可能刚被审过），授权位没改成，请刷新看看。");
        log.info("DispatchService.updateAuths: order={} 授权位已改，release={}, version={}", orderNo, willRelease, v);
        return Outcome.success("授权位已更新" + (willRelease ? "，版本号 " + v + "（" + vb + "）" : "") + "。",
                get(orderNo), null);
    }

    /**
     * 补写备注（只给人看，不进任何业务判断）。
     *
     * <p>备注不放进 {@link #create} 的签名：AI 建单不需要它，多一个参数就多一个
     * 让 AI 往单子里塞话的口子。人要写就后台写。
     */
    @Transactional
    public void updateRemark(String orderNo, String remark) {
        if (orderNo == null || orderNo.isBlank()) return;
        headerMapper.update(null, new UpdateWrapper<DispatchHeader>()
                .eq("order_no", orderNo.trim())
                .set("remark", remark)
                .set("updated_at", LocalDateTime.now()));
    }

    /** 后台列表用：按状态统计各多少张，给页面顶部做角标。 */
    public java.util.Map<String, Long> countByStatus() {
        java.util.Map<String, Long> m = new java.util.LinkedHashMap<>();
        for (String st : List.of(DispatchHeader.ST_REVIEWING, DispatchHeader.ST_READY,
                DispatchHeader.ST_RUNNING, DispatchHeader.ST_CONFIRMING,
                DispatchHeader.ST_VERIFYING, DispatchHeader.ST_DONE, DispatchHeader.ST_CANCELLED)) {
            Long c = headerMapper.selectCount(new QueryWrapper<DispatchHeader>().eq("status", st));
            m.put(st, c == null ? 0L : c);
        }
        return m;
    }
}
