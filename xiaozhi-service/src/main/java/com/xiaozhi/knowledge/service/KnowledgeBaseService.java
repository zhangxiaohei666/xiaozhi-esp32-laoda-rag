package com.xiaozhi.knowledge.service;

import com.xiaozhi.common.model.bo.KnowledgeBaseBO;

import java.util.List;

/**
 * 知识库（分组）的本地操作。只管 MySQL，不碰向量库与文件系统。
 *
 * <p>职责边界与 {@code KnowledgeDocService} 一致：<b>对外只交付 BO</b>，
 * DO 不出本模块（架构测试 {@code ModuleBoundaryTest} 会拦）。
 *
 * <p><b>为什么单独一个 Service 而不是塞进 KnowledgeDocService</b>：
 * 库的生命周期（建/删/改配置）与文档的入库流程是两件不同的事，
 * 混在一起会让 {@code KnowledgeDocService} 从"文档账本"膨胀成"什么都管"。
 *
 * <p><b>本接口不做的判断</b>：能不能写某个库，由 {@code KnowledgeAccessGuard} 判
 * （那里有 Sa-Token 的当前用户与管理员身份）。这里只提供数据。
 */
public interface KnowledgeBaseService {

    /** 按主键查；不存在返回 {@code null}。 */
    KnowledgeBaseBO get(Long id);

    /** 默认库（{@code id=1} 校园公共资料）；不存在返回 {@code null}。 */
    KnowledgeBaseBO getDefault();

    /**
     * 取某个用户的默认私有库（「我的私人资料」），没有就建一个。
     *
     * <p><b>为什么需要它</b>：上传接口加了 {@code kbId} 之后，旧前端与抓取脚本还在
     * "不指定库"地上传。普通用户若不指定库就落到公共库，会被 {@code assertCanWriteKb}
     * 拦下（只有管理员能写公共库），表现为"以前能传、现在 403"。
     * 所以不指定库的普通用户，落到他自己的私有库，必要时自动建。
     *
     * <p>每个用户<b>只认一个</b>默认私有库（按 id 最小的那个），用户自己建的其它私有库不会被这里选中。
     */
    KnowledgeBaseBO getOrCreatePrivate(Integer ownerId);

    /**
     * 我能看到的库列表（<b>含停用库</b>）。库管理、上传下拉、账本统计都用它。
     *
     * <p>管理员 = 全部库；普通用户 = 所有公共库 + 自己名下的库。
     *
     * <p><b>不过滤 {@code enabled}</b>：停用只是"不参与检索"，不是"从我眼前消失"。
     * 若过滤掉，库主再也看不到自己停用的库，也就没法把它重新启用。
     * 每条带 {@code enabled}，由调用方决定是否置灰、是否允许选中。
     *
     * @param userId 当前用户；{@code null} 时只返回公共库（fail-closed）
     * @param admin  是否管理员
     */
    List<KnowledgeBaseBO> listVisible(Integer userId, boolean admin);

    /**
     * 我能检索的库号（<b>只含 {@code enabled=1}</b>）。<b>检索侧唯一入口</b>。
     *
     * <p>与 {@link #listVisible} 的差别就是剔除停用库：停用库里的资料不该被搜出来，
     * 但账本里仍然存在、仍然能管理。这是本项目唯一需要区分两个口径的地方。
     *
     * <p><b>可能为空</b>。调用方必须把空列表当"什么都查不到"处理，
     * 绝不能让它退化成"不过滤"——那等于把全库放开。
     */
    List<Long> visibleKbIds(Integer userId, boolean admin);

    /**
     * 账本口径的可见库号（<b>含停用库</b>）。
     *
     * <p>给文档列表 / 统计 / 归类用：这些地方看的是"账本里有什么"。
     * 停用库的资料还在账本里，必须数得到、看得见、删得掉。
     *
     * <p><b>必须与 {@link #visibleKbIds} 分开</b>：合成一个口径只有两种结果——
     * 要么停用的库看不见、没法重新启用；要么停用库的资料还能被搜出来。
     */
    List<Long> visibleKbIdsIncludeDisabled(Integer userId, boolean admin);

    /**
     * 某人名下的私有库号（<b>不分启用状态</b>）。只给上传配额用。
     *
     * <p><b>为什么要含停用的库</b>：配额如果只数启用库，用户就能
     * "建库 → 传满 → 停用 → 再建库"绕过上限。停用的库仍占着磁盘和向量，
     * 理应继续占额度。
     *
     * @param ownerId 为 null 时返回空列表
     */
    List<Long> privateKbIdsOf(Integer ownerId);

    /**
     * 建库，自增主键回填到入参 {@code id}。
     *
     * <p>空字段会填默认值：{@code scope=private}、{@code chunkMethod=AUTO}、
     * {@code chunkTokenNum=512}、{@code chunkOverlap=100}、{@code enabled=1}。
     *
     * @throws org.springframework.dao.DuplicateKeyException 同一归属下重名（{@code uk_owner_name}）
     */
    void insert(KnowledgeBaseBO bo);

    /**
     * 更新库的<b>可改字段</b>：{@code name / description / chunkMethod / chunkTokenNum /
     * chunkOverlap / enabled}。
     *
     * <p><b>不更新 {@code scope} 与 {@code ownerId}</b>：改可见性和改归属是越权高风险操作，
     * 必须走单独的、带二次确认的接口。这里静默忽略，避免"改个名字顺手把私有库改成公共库"。
     */
    void update(KnowledgeBaseBO bo);

    /**
     * 删库。<b>非空库拒绝删除</b>，默认库拒绝删除。
     *
     * <p>为什么不做级联：删一个库要同时清向量、原文文件、文档账本、块账本四处，
     * 任一处失败就是脏数据。强制先清空再删，成本低且可逆。
     *
     * @throws com.xiaozhi.common.exception.OperationFailedException 非空或默认库
     */
    void delete(Long id);

    /** 库里文档数（所有状态都算）。 */
    long countDocs(Long kbId);

    /**
     * 校验库存在且启用，否则抛异常。入库与检索前调用。
     *
     * @throws com.xiaozhi.common.exception.ResourceNotFoundException 库不存在
     * @throws com.xiaozhi.common.exception.OperationFailedException  库已停用
     */
    KnowledgeBaseBO assertEnabled(Long kbId);
}
