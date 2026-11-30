package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 编辑音色。
 *
 * <p>provider 和 voiceValue 不允许改：它们会被 sys_role.voiceName 引用，改了等于让已有角色失声。
 */
@Data
@Schema(description = "编辑音色")
public class VoiceUpdateReq {

    @Schema(description = "显示名")
    @Size(max = 64, message = "显示名最多 64 个字符")
    private String label;

    @Schema(description = "语言标签")
    @Size(max = 32, message = "语言标签最多 32 个字符")
    private String language;

    @Schema(description = "standard-标准音色，cloned-复刻音色")
    private String voiceType;

    @Schema(description = "free-免费，paid-付费")
    private String costType;

    @Schema(description = "全局状态：1-上架，0-下架")
    private String state;

    @Schema(description = "是否开放给私人角色：1-是，0-否")
    private String privateEnabled;

    @Schema(description = "排序，越小越靠前")
    private Integer sort;

    @Schema(description = "备注")
    @Size(max = 255, message = "备注最多 255 个字符")
    private String remark;
}
