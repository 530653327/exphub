package com.exphub.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 派单系统全局设置（key-value）。
 *
 * <p>为什么不放 dispatch_header：自动审核开关是系统级配置，与某张单无关；
 * 塞进 header 会变成每张单都带一列含义相同的冗余字段，改开关还得逐单更新（W-20261126-000003）。
 *
 * <p>当前只有一个键：{@code auto_approve}（值 "1" = 开，"0" = 关，默认关）。
 */
@Data
@TableName("dispatch_setting")
public class DispatchSetting {

    /** key 由代码写死，不是数据库自增 */
    @TableId(type = IdType.INPUT)
    private String settingKey;

    private String settingValue;

    private LocalDateTime updatedAt;
}
