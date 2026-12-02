package com.xiaozhi.knowledge;

import lombok.Data;

/**
 * 建库 / 改库的请求体。
 *
 * <p><b>没有 userId 字段</b>：归属人从会话取，前端传什么都不认。
 *
 * <p>可见性 {@link #scope}：普通用户只能建 {@code private}；只有管理员能建 {@code shared}
 * （沿用 {@code KnowledgeAccessGuard.assertCanCreateScope}，与旧上传接口同一套判断）。
 */
@Data
public class KnowledgeBaseReq {

    /** 库名，同一归属下不可重名。 */
    private String name;

    /** shared / private；不传按 private。 */
    private String scope;

    /** 说明，可空。 */
    private String description;

    /**
     * 切法。不传按 {@code AUTO}（沿用老的自动判类型，存量块不变）。
     *
     * <p>可选值只有 AUTO / OVERLAP（旧值 NAIVE 等价，其他值一律回退 AUTO）。
     * TABLE / LAW / QA / ONE / GENERAL 是切块时自动判定的文档类型，不是可填的值。
     */
    private String chunkMethod;

    /** 块目标 token，可空（默认 512）。AUTO 切法忽略它。 */
    private Integer chunkTokenNum;

    /** 相邻块重叠字符数，可空（默认 100）。AUTO 切法忽略它。 */
    private Integer chunkOverlap;

    /** 1-启用 0-停用；不传按启用。 */
    private Integer enabled;
}
