package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Schema(description = "音色目录项")
public class VoiceResp {

    private Integer voiceId;
    private String provider;
    /** 音色值；字段名用 value 与既有前端「音色值」保持一致 */
    private String value;
    private String label;
    private String language;
    private String voiceType;
    private String costType;
    private String state;
    private Boolean privateEnabled;
    private Boolean privateDefault;
    private Integer sort;
    private String remark;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
