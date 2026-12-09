package com.exphub.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 经验使用按天聚合（派单 W-20261209-000024）。
 *
 * <p>看板只读本表，不每次扫明细。一行 = (stat_date, doc_id) 唯一，
 * 由 ExpUsageService.rollup 从 exp_usage_log 聚合写入（INSERT ... ON DUPLICATE KEY UPDATE）。
 * 明细保留 90 天、本表长期保留，所以超过窗口后趋势仍可查。
 */
@Data
@TableName("exp_usage_daily")
public class ExpUsageDaily {

    @TableId(type = IdType.AUTO)
    private Long id;

    private LocalDate statDate;

    private Long docId;

    /** 被搜出次数 */
    private Integer hitCount;

    /** 被点开次数 */
    private Integer readCount;

    /** 反馈有帮助次数 */
    private Integer feedbackUseful;

    /** 反馈总次数 */
    private Integer feedbackTotal;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
