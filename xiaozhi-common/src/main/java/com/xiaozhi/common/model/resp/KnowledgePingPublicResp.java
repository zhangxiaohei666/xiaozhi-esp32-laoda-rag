package com.xiaozhi.common.model.resp;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * RAG 连通性自检的「普通用户版」出参。
 *
 * <p>与 {@link KnowledgePingResp} 的分工：
 * <ul>
 *   <li>管理员看全量诊断（地址、集合名、点数、embedding 配置、异常摘要），用于排障</li>
 *   <li>普通用户只知道「能不能用」，避免把 Qdrant 地址、集合名、内部异常带回前端</li>
 * </ul>
 *
 * <p>不要往这个类里加诊断字段。普通用户能看到的只有 available / message 两项，
 * 需要排查时请让管理员登录后再调 /api/knowledge/ping。
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "RAG 连通性自检结果（普通用户版）")
public class KnowledgePingPublicResp {

    @Schema(description = "知识库当前是否可用")
    private Boolean available;

    @Schema(description = "给用户看的提示，不含任何内部地址或异常信息")
    private String message;
}
