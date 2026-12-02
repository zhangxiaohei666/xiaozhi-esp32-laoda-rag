package com.xiaozhi.common.model.resp;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库（分组）出参。
 *
 * <p>与 {@code KnowledgeBaseBO} 的差别：
 * <ul>
 *   <li>多了 {@link #docCount}：库里文档数，由 Controller 现查现填（列表页要显示"N 篇"）</li>
 *   <li>不带 {@code ownerName}：前端只需要知道"是不是我的"，用 {@code ownerId} + 当前登录用户即可判断</li>
 * </ul>
 */
@Data
public class KnowledgeBaseResp {

    private Long id;

    private String name;

    /** shared / private */
    private String scope;

    /** 归属人；公共库为 0 */
    private Integer ownerId;

    /** 切法：AUTO / OVERLAP（旧值 NAIVE 兼容）；TABLE/LAW/QA/ONE/GENERAL 是自动判定的文档类型 */
    private String chunkMethod;

    private Integer chunkTokenNum;

    /** 重叠字符数（非 token） */
    private Integer chunkOverlap;

    private String description;

    /** 1-启用 0-停用 */
    private Integer enabled;

    /** 库里文档数（所有状态都算） */
    private Long docCount;

    private LocalDateTime createTime;
}
