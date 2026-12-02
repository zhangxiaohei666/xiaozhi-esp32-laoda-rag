package com.xiaozhi.knowledge.service;

import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.bo.KnowledgeChunkBO;
import com.xiaozhi.common.model.bo.KnowledgeDocBO;

import java.util.List;
import java.util.Map;

/**
 * 知识库文档的**本地账本**操作（只管 MySQL，不碰向量库）。
 *
 * <p>为什么要有这本账：Qdrant 只记得"有哪些点"，它不知道"我传过哪些文件、处理成功没、几块"。
 * 删除一份资料也要先知道它对应哪个 id 才能去 Qdrant 精准删。
 *
 * <p>职责边界：
 * <ul>
 *   <li>本接口：MySQL 增删改查（文档 + 分块目录），<b>对外只交付 BO</b></li>
 *   <li>{@code KnowledgeIngestAppService}（server 模块）：把"落盘文件 → 解析向量化 → 回写账本"串起来</li>
 *   <li>{@code RetrievalService}：只查 Qdrant，不查本接口</li>
 * </ul>
 *
 * <p>⚠️ <b>为什么返回值是 BO 而不是 DO</b>：项目分层规范要求 DO 只在 service 模块内流转。
 * server 层拿到 DO 就等于绕开了 Service 与 Convert，表结构会直接泄到 web 层
 * （架构测试 {@code ModuleBoundaryArchTest.serverModuleDoesNotDependOnDal} 会拦）。
 */
public interface KnowledgeDocService {

    /**
     * 插入一条 status=processing 的记录。
     *
     * <p>自增主键会回填到入参对象的 {@code id} 字段上，调用方插入后可直接读取。
     *
     * @throws org.springframework.dao.DuplicateKeyException 同一用户上传同一内容时
     *         （命中 uk_owner_hash），调用方应转成"更新已有记录"
     */
    void insertProcessing(KnowledgeDocBO doc);

    /** 入库成功：更新字数、块数、状态与原文路径。 */
    void markSuccess(Long id, int charCount, int chunkCount, String filePath, String docType);

    /** 入库失败：记录原因，便于排查（扫描件 PDF、embedding 401 等）。 */
    void markFailed(Long id, String errorMsg);

    /**
     * 重新入库已有文档：更新元信息并把状态重置为 processing，清空旧错误与旧统计。
     *
     * <p>用于「同一份内容再次上传」的场景 —— 此时复用已有的 id，
     * 而不是新建一条记录，否则文档会变成两条。
     *
     * @param doc 必须带 {@code id}；其余字段（标题/归类/可见性/链接等）会一并更新
     */
    void resetToProcessing(KnowledgeDocBO doc);

    /** 全量替换某文档的分块目录（先删后插，幂等）。 */
    void replaceChunks(Long docId, List<KnowledgeChunkBO> chunks);

    /** 按主键查；不存在时返回 null。 */
    KnowledgeDocBO get(Long id);

    /**
     * 按「所属库 + 内容指纹」查，用于去重。
     *
     * <p><b>2026-12-01 由 {@code findByOwnerAndHash(userId, hash)} 改来</b>：
     * 去重维度从"谁传的"变成"传进哪个库"。同一个库里同一份内容只留一条，
     * 同一份文件放进两个库算两条（各自有自己的块与向量）。
     *
     * <p>这也意味着 <b>公共库里 A 传过的文件，B 再传不会新增记录</b>，
     * 而是复用 A 那条（{@code userId} 仍是 A）。这是"公共库只留一份"的必然结果。
     */
    KnowledgeDocBO findByKbAndHash(Long kbId, String contentHash);

    /** 分块目录，按 chunkIndex 升序（不含正文）。 */
    List<KnowledgeChunkBO> listChunks(Long docId);

    /**
     * 分页查询。
     *
     * @param kbId        非空时只看这个库；为空表示不限库
     * @param ownerUserId 非空时按「我能看到的库」过滤
     *                    （= {@code KnowledgeBaseService#visibleKbIdsIncludeDisabled}，含停用库）；
     *                    为 null 表示不限（管理员看全量账本）
     */
    PageResult<KnowledgeDocBO> page(int pageNo, int pageSize,
                                    Long kbId, String category, String status, String scope, String keyword,
                                    Integer ownerUserId);

    /** 删除账本（分块先删，文档后删）。 */
    void delete(Long id);

    /**
     * 某用户名下私有库里的文档数（<b>所有状态、含停用的库</b>）。
     *
     * <p>用于上传配额：processing / failed 也占名额，否则失败重传可以无限绕过；
     * 删除后自然释放。管理员与公共库的文档不计入。
     *
     * <p><b>2026-12-01 起不看 {@code doc.scope}</b>：直接数他名下私有库里的文档。
     * 含停用库是有意的，否则"建库→传满→停用→再建库"能绕过上限。
     */
    long countPrivateByOwner(Integer userId);

    /**
     * 统计。
     *
     * @param ownerUserId 非空时只统计「我能看到的库」；为 null 表示全量
     */
    Map<String, Object> stats(Integer ownerUserId);

    /**
     * 已有的归类取值（供前端下拉），只返回非空值。
     *
     * @param ownerUserId 非空时只取「我能看到的库」里的归类；为 null 表示全量
     */
    List<String> listCategories(Integer ownerUserId);
}