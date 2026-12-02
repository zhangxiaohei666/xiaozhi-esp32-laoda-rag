package com.xiaozhi.common.model.bo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库（分组）业务对象。
 *
 * <p>与 {@code KnowledgeBaseDO} 字段一一对应 —— 这不是冗余：项目分层规范要求
 * DO 只在 service 模块内流转，server 层与前端拿到的是 BO / Resp，
 * 表结构变化不外泄（架构测试 {@code ModuleBoundaryTest} 会拦）。
 *
 * <p>语义与限制见 {@code KnowledgeBaseDO}：只有 ownerId 一个人，没有成员表；
 * ownerId=0 表示公共库。
 */
@Data
public class KnowledgeBaseBO {

    /** 默认库主键：存量资料的落点。 */
    public static final long DEFAULT_ID = 1L;

    /** 公共库的归属人（0 表示无主）。 */
    public static final int OWNER_PUBLIC = 0;

    /** 可见性：所有人可见。 */
    public static final String SCOPE_SHARED = "shared";

    /** 可见性：仅库主可见。 */
    public static final String SCOPE_PRIVATE = "private";

    /** 切法：自动判类型（沿用老 classify）。 */
    public static final String METHOD_AUTO = "AUTO";

    /** 启用。 */
    public static final int ENABLED_YES = 1;

    /** 停用。 */
    public static final int ENABLED_NO = 0;

    private Long id;

    private String name;

    /** shared / private */
    private String scope;

    /** 归属人；公共库为 0。 */
    private Integer ownerId;

    /** 切法：AUTO / OVERLAP（旧值 NAIVE 兼容）。TABLE/LAW/QA/ONE/GENERAL 是自动判定的文档类型，不是这里可填的值 */
    private String chunkMethod;

    private Integer chunkTokenNum;

    /** 重叠字符数（非 token）。 */
    private Integer chunkOverlap;

    private String description;

    /** 1-启用 0-停用 */
    private Integer enabled;

    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /**
     * 是否公共库。
     *
     * <p>方法名故意<b>不叫 {@code isShared}</b>：MapStruct 会把 {@code isXxx} 当成属性 {@code xxx}
     * 参与映射，和本类的同名字段撞车。这里用非 getter 命名，让它只当普通方法。
     */
    public boolean sharedScope() {
        return SCOPE_SHARED.equalsIgnoreCase(scope);
    }

    /** 是否启用。null 视为启用（老数据宽容）。同样避开 {@code isXxx} 命名。 */
    public boolean active() {
        return enabled == null || enabled == ENABLED_YES;
    }
}
