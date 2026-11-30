package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
@Schema(description = "新增音色")
public class VoiceCreateReq {

    @Schema(description = "提供方，需与语音合成配置的 provider 对齐；edge 不需要配置", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "提供方不能为空")
    @Size(max = 32, message = "提供方最多 32 个字符")
    private String provider;

    @Schema(description = "音色值，保存角色时原样使用", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "音色值不能为空")
    @Size(max = 128, message = "音色值最多 128 个字符")
    private String voiceValue;

    @Schema(description = "显示名", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "显示名不能为空")
    @Size(max = 64, message = "显示名最多 64 个字符")
    private String label;

    @Schema(description = "语言标签，默认 zh-CN")
    @Size(max = 32, message = "语言标签最多 32 个字符")
    private String language;

    @Schema(description = "standard-标准音色，cloned-复刻音色；默认 standard")
    private String voiceType;

    @Schema(description = "free-免费，paid-付费；默认 free")
    private String costType;

    @Schema(description = "排序，越小越靠前；不传自动追加到末尾")
    private Integer sort;

    @Schema(description = "备注")
    @Size(max = 255, message = "备注最多 255 个字符")
    private String remark;
}
