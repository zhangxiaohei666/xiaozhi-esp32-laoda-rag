package com.xiaozhi.knowledge.dal.mysql.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.xiaozhi.common.dal.mysql.dataobject.BaseDO;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 知识库（分组）—— 用户 → <b>库</b> → 文档 → 块 里的第三级之上那一层。
 *
 * <p><b>为什么要这一层</b>（2026-12-01）：改造前是"全局一套切块参数 + scope 二值可见性"，
 * 加一份新资料只能在 shared / private 里二选一，切法由 {@code classify} 数行数猜，
 * 可见性只有"所有人"和"仅自己"两档。以后要持续加公共资料、还要让大量私有资料混着查，
 * 这两个抽屉装不下。
 *
 * <p><b>库承载三件事</b>：
 * <ul>
 *   <li><b>切法</b>：{@link #chunkMethod}。{@code AUTO} 保留老行为（自动判类型），
 *       其余值固定切法。这样存量 73 篇的 188 块可以一个不差地保住。</li>
 *   <li><b>参数</b>：{@link #chunkTokenNum} / {@link #chunkOverlap}。
 *       注意 {@code AUTO} 忽略这两个字段，仍用 {@code KnowledgeChunker} 里的常量。</li>
 *   <li><b>可见性</b>：{@link #scope} + {@link #ownerId}。</li>
 * </ul>
 *
 * <p><b>⚠️ 仍然没有"成员"概念</b>：只有 {@link #ownerId} 一个人。所以可见性只有三档——
 * 公共库所有人、私有库仅库主、其余看不到。做不到"某个学院只给本院师生看"，
 * 那需要额外的成员表，本期明确不做（见方案 §六）。
 *
 * <p><b>⚠️ {@link #ownerId} 用 0 表示公共库</b>，不是某个真实用户。
 * 查询时要写 {@code scope='shared' OR ownerId=?}，不能只比 ownerId，
 * 否则普通用户会看不到公共库。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_knowledge_base")
public class KnowledgeBaseDO extends BaseDO {

    /** 默认库主键。存量 73 篇全部落在这里，禁止删除、禁止改 scope。 */
    public static final long DEFAULT_ID = 1L;

    /** 公共库的归属人：不是真实用户 id，0 表示"公共 / 无主"。 */
    public static final int OWNER_PUBLIC = 0;

    /** 可见性：所有人可见。 */
    public static final String SCOPE_SHARED = "shared";

    /** 可见性：仅库主可见。 */
    public static final String SCOPE_PRIVATE = "private";

    /** 切法：自动判类型（沿用老 {@code classify}，保证存量块不变）。 */
    public static final String METHOD_AUTO = "AUTO";

    /** 启用。 */
    public static final int ENABLED_YES = 1;

    /** 停用：检索不下发，列表里仍可见。 */
    public static final int ENABLED_NO = 0;

    /** 主键。自增。 */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 库名，同一归属下不可重名（{@code uk_owner_name}）。 */
    private String name;

    /** 可见性：shared / private。 */
    private String scope;

    /** 归属人；公共库为 {@link #OWNER_PUBLIC}。 */
    private Integer ownerId;

    /** 切法：AUTO / OVERLAP（旧值 NAIVE 兼容）；TABLE/LAW/QA/ONE/GENERAL 是自动判定的文档类型，不是可填值。 */
    private String chunkMethod;

    /** 块目标 token。{@code AUTO} 忽略此列。 */
    private Integer chunkTokenNum;

    /** 相邻块重叠字符数（<b>不是 token</b>）。{@code AUTO} 忽略此列。 */
    private Integer chunkOverlap;

    /** 说明。 */
    private String description;

    /** 1-启用 0-停用。 */
    private Integer enabled;
}
