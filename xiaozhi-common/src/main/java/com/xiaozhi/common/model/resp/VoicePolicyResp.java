package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 管理员页的「私人角色可发音色」策略与完整目录。 */
@Data
@Schema(description = "私人角色音色开放策略")
public class VoicePolicyResp {

    @Schema(description = "当前开放给普通用户的音色值")
    private List<String> privateEnabled;

    @Schema(description = "新私人角色的默认音色")
    private String privateDefault;

    @Schema(description = "完整音色目录（含未开放的，供后台勾选）")
    private List<VoiceItem> voices;

    @Data
    @Schema(description = "音色目录项")
    public static class VoiceItem {

        private Integer voiceId;
        private String provider;
        private String value;
        private String label;
        private String language;
        private String voiceType;
        private String costType;
        private String state;
        private Integer sort;
        private String remark;

        @Schema(description = "是否开放给普通用户")
        private Boolean privateEnabled;

        @Schema(description = "是否是私人角色默认音色")
        private Boolean privateDefault;
    }
}
