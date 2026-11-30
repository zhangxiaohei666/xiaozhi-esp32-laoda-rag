package com.xiaozhi.config.dal.mysql.dataobject;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.xiaozhi.common.dal.mysql.dataobject.BaseDO;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_voice")
public class VoiceDO extends BaseDO {

    @TableId(value = "voiceId", type = IdType.AUTO)
    private Integer voiceId;

    private String provider;
    private String voiceValue;
    private String label;
    private String language;
    private String voiceType;
    private String costType;
    private String state;
    private String privateEnabled;
    private String privateDefault;
    private Integer sort;
    // 备注允许被清空，默认的 null 跳过策略会让「删掉备注」保存不生效
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String remark;
    private Integer createBy;
    private Integer updateBy;
}
