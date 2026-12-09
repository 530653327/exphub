package com.exphub.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 经验使用埋点明细（派单 W-20261209-000024）。
 *
 * <p>把「哪条经验真被用过」的信号下沉到 doc 粒度：
 * <ul>
 *   <li>HIT — search_experience 返回后落命中的 doc id + 排名（只记前 10 条）</li>
 *   <li>READ — get_experience_detail / batch_get 落被点开的 doc id</li>
 *   <li>FEEDBACK — report_experience_result 落「帮没帮上」结构化结果</li>
 * </ul>
 *
 * <p>⚠️ 只追加，运行期禁止 update/delete 明细行；埋点失败一律吞掉，绝不影响工具返回。
 * 本实体只承担写入；看板查询走 {@code ExpUsageDaily} 聚合表（见对应 Mapper）。
 */
@Data
@TableName("exp_usage_log")
public class ExpUsageLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** HIT / READ / FEEDBACK */
    private String eventType;

    /** HIT 批次号（同一次 search 共用）；READ / FEEDBACK 为 NULL */
    private String batchId;

    private Long docId;

    /** HIT 排名位次（1-10）；其它事件为 NULL */
    private Integer rankNo;

    /** HIT 搜索原文，应用层截断 200 字；其它事件为 NULL */
    private String queryText;

    /** FEEDBACK：1=有帮助 0=没帮助；其它事件为 NULL */
    private Integer helpful;

    /** 助手名（Key 绑定名或自报） */
    private String assistant;

    /** 角色头归一后的正名 */
    private String role;

    private LocalDateTime createdAt;
}
