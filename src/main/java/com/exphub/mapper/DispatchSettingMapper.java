package com.exphub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.exphub.entity.DispatchSetting;

/** 派单全局设置读写；业务层只 selectById + insert/update，无复杂查询。 */
public interface DispatchSettingMapper extends BaseMapper<DispatchSetting> {
}
