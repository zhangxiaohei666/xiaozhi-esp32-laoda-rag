package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 管理员保存「私人角色可发音色」策略的请求体。 */
@Data
@Schema(description = "私人角色音色开放策略")
public class VoicePolicyReq {

    @Schema(description = "开放给普通用户的音色值列表，至少 1 个")
    private List<String> privateEnabled;

    @Schema(description = "新私人角色的默认音色，必须在 privateEnabled 里")
    private String privateDefault;
}
