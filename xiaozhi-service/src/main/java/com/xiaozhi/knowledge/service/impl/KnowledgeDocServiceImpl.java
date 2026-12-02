package com.xiaozhi.knowledge.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.bo.KnowledgeChunkBO;
import com.xiaozhi.common.model.bo.KnowledgeDocBO;
import com.xiaozhi.knowledge.convert.KnowledgeConvert;
import com.xiaozhi.knowledge.dal.mysql.dataobject.KnowledgeChunkDO;
import com.xiaozhi.knowledge.dal.mysql.dataobject.KnowledgeDocDO;
import com.xiaozhi.knowledge.dal.mysql.mapper.KnowledgeChunkMapper;
import com.xiaozhi.knowledge.dal.mysql.mapper.KnowledgeDocMapper;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import com.xiaozhi.knowledge.service.KnowledgeDocService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库账本的 MySQL 实现。只做本地库，不涉及 Qdrant 与文件系统。
 *
 * <p>2026-11-01 重构要点：
 * <ul>
 *   <li>主键从内容哈希字符串改为自增 BIGINT，{@code insertProcessing} 不再"先删后插"</li>
 *   <li>去重交给唯一索引 {@code uk_kb_hash (kbId, contentHash)}（2026-12-01 由
 *       {@code uk_owner_hash} 改来：去重维度从"谁传的"变成"传进哪个库"），
 *       重复插入会抛 {@code DuplicateKeyException}，由编排层转成"更新已有记录"</li>
 *   <li>新增 {@link #findByKbAndHash} 与 {@link #resetToProcessing}，
 *       支持"同一内容重新入库时复用同一个 id"</li>
 * </ul>
 *
 * <p>2026-11-03 分层修正：本实现是 <b>DO 的边界</b> —— 入参出参全部用 BO，
 * DO 只在本类内部出现。这样 server 层（Controller / AppService）看不到持久化形状，
 * 满足架构测试 {@code serverModuleDoesNotDependOnDal}。
 */
@Slf4j
@Service
public class KnowledgeDocServiceImpl implements KnowledgeDocService {

    @Resource
    private KnowledgeDocMapper docMapper;

    @Resource
    private KnowledgeChunkMapper chunkMapper;

    /** DO ↔ BO 转换（MapStruct 生成实现）。 */
    @Resource
    private KnowledgeConvert knowledgeConvert;

    /**
     * 库表读取入口。
     *
     * <p><b>2026-12-01 的口径统一</b>：文档的可见性由「所属库」决定，
     * {@code doc.scope} 自此只是冗余展示列、不参与任何过滤。
     *
     * <p><b>依赖方向是单向的</b>：{@code KnowledgeBaseServiceImpl} 只用 Mapper，
     * 不会反过来依赖本类，因此这里注入库服务不会形成循环。
     */
    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    @Override
    public void insertProcessing(KnowledgeDocBO doc) {
        KnowledgeDocDO row = toDO(doc);
        if (row.getStatus() == null) {
            row.setStatus(KnowledgeDocDO.STATUS_PROCESSING);
        }
        if (row.getHashVersion() == null) {
            row.setHashVersion(KnowledgeDocDO.HASH_VERSION_CURRENT);
        }
        // 纯插入：自增主键会回填到 row.id，再写回 BO
        docMapper.insert(row);
        doc.setId(row.getId());
        log.info("知识库落账: id={}, 文件={}, hash={}, status={}",
                row.getId(), row.getFileName(), brief(row.getContentHash()), row.getStatus());
    }

    @Override
    public void markSuccess(Long id, int charCount, int chunkCount, String filePath, String docType) {
        KnowledgeDocDO update = new KnowledgeDocDO();
        update.setId(id);
        update.setCharCount(charCount);
        update.setChunkCount(chunkCount);
        update.setStatus(KnowledgeDocDO.STATUS_SUCCESS);
        update.setErrorMsg("");
        if (StringUtils.hasText(filePath)) {
            update.setFilePath(filePath);
        }
        // 实际使用的形态（自动判定或用户指定）；0 块时为空，保持原值
        if (StringUtils.hasText(docType)) {
            update.setDocType(docType);
        }
        docMapper.updateById(update);
    }

    @Override
    public void markFailed(Long id, String errorMsg) {
        KnowledgeDocDO update = new KnowledgeDocDO();
        update.setId(id);
        update.setStatus(KnowledgeDocDO.STATUS_FAILED);
        update.setErrorMsg(truncate(errorMsg, 900));
        docMapper.updateById(update);
        log.warn("知识库入库失败: id={}, 原因={}", id, errorMsg);
    }

    @Override
    public void resetToProcessing(KnowledgeDocBO doc) {
        if (doc == null || doc.getId() == null) {
            throw new IllegalArgumentException("resetToProcessing 需要带 id");
        }
        KnowledgeDocDO update = new KnowledgeDocDO();
        update.setId(doc.getId());
        // 元信息可能被用户改过（归类 / 形态 / 可见性 / 链接 / 发布日期），一并更新
        update.setTitle(doc.getTitle());
        update.setCategory(doc.getCategory());
        // 用户重传时可能换了一个形态：按本次声明的覆盖；传 null 表示他这轮没选，退回自动判定
        update.setDeclaredType(doc.getDeclaredType());
        update.setScope(doc.getScope());
        update.setFileName(doc.getFileName());
        update.setUrl(doc.getUrl());
        update.setPublishDate(doc.getPublishDate());
        update.setStatus(KnowledgeDocDO.STATUS_PROCESSING);
        update.setErrorMsg("");
        update.setCharCount(0);
        update.setChunkCount(0);
        docMapper.updateById(update);
        log.info("知识库文档重置为处理中（重新入库）: id={}", doc.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceChunks(Long docId, List<KnowledgeChunkBO> chunks) {
        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunkDO>().eq(KnowledgeChunkDO::getDocId, docId));
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        // kbId 以文档账本为准：块表是冗余列，调用方传的可能过期
        KnowledgeDocDO doc = docMapper.selectById(docId);
        Long kbId = doc == null ? null : doc.getKbId();
        for (KnowledgeChunkBO chunk : chunks) {
            KnowledgeChunkDO row = new KnowledgeChunkDO();
            // 主键自增，显式置空避免调用方误传
            row.setId(null);
            row.setDocId(docId);
            row.setKbId(chunk.getKbId() != null ? chunk.getKbId() : kbId);
            row.setChunkIndex(chunk.getChunkIndex());
            row.setHeading(chunk.getHeading());
            row.setCharCount(chunk.getCharCount());
            chunkMapper.insert(row);
        }
    }

    @Override
    public KnowledgeDocBO get(Long id) {
        if (id == null) {
            return null;
        }
        return knowledgeConvert.toBO(docMapper.selectById(id));
    }

    @Override
    public KnowledgeDocBO findByKbAndHash(Long kbId, String contentHash) {
        if (kbId == null || !StringUtils.hasText(contentHash)) {
            return null;
        }
        return knowledgeConvert.toBO(docMapper.selectOne(new LambdaQueryWrapper<KnowledgeDocDO>()
                .eq(KnowledgeDocDO::getKbId, kbId)
                .eq(KnowledgeDocDO::getContentHash, contentHash)
                .last("LIMIT 1")));
    }

    @Override
    public List<KnowledgeChunkBO> listChunks(Long docId) {
        if (docId == null) {
            return List.of();
        }
        List<KnowledgeChunkDO> rows = chunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunkDO>()
                .eq(KnowledgeChunkDO::getDocId, docId)
                .orderByAsc(KnowledgeChunkDO::getChunkIndex));
        List<KnowledgeChunkBO> result = new ArrayList<>(rows.size());
        for (KnowledgeChunkDO row : rows) {
            result.add(knowledgeConvert.toBO(row));
        }
        return result;
    }

    @Override
    public PageResult<KnowledgeDocBO> page(int pageNo, int pageSize,
                                           Long kbId, String category, String status, String scope, String keyword,
                                           Integer ownerUserId) {
        LambdaQueryWrapper<KnowledgeDocDO> qw = new LambdaQueryWrapper<>();
        if (kbId != null) {
            qw.eq(KnowledgeDocDO::getKbId, kbId);
        }
        if (StringUtils.hasText(category)) {
            qw.eq(KnowledgeDocDO::getCategory, category);
        }
        if (StringUtils.hasText(status)) {
            qw.eq(KnowledgeDocDO::getStatus, status);
        }
        if (StringUtils.hasText(scope)) {
            qw.eq(KnowledgeDocDO::getScope, scope);
        }
        if (StringUtils.hasText(keyword)) {
            qw.and(w -> w.like(KnowledgeDocDO::getTitle, keyword)
                    .or().like(KnowledgeDocDO::getFileName, keyword));
        }
        // 非管理员：按「我能看到的库」过滤，与 stats / listCategories / 检索同一口径。
        // 2026-12-01 由 doc.scope 改来：可见性挂在库上，改库的 scope 立刻生效，
        // 不用同步刷 73 行文档的冗余列。scope 查询参数仍按冗余列过滤（只读查询、无副作用），
        // 与本条件 AND 组合，互不覆盖。
        if (ownerUserId != null) {
            List<Long> ledgerKbIds = knowledgeBaseService.visibleKbIdsIncludeDisabled(ownerUserId, false);
            if (ledgerKbIds.isEmpty()) {
                // 一个可见库都没有：直接空页。绝不能把空 IN 当成"不过滤"——那等于放开全库
                return new PageResult<>(List.of(), 0L, pageNo, pageSize);
            }
            qw.in(KnowledgeDocDO::getKbId, ledgerKbIds);
        }
        qw.orderByDesc(KnowledgeDocDO::getCreateTime);

        IPage<KnowledgeDocDO> page = docMapper.selectPage(new Page<>(pageNo, pageSize), qw);
        List<KnowledgeDocBO> bos = new ArrayList<>(page.getRecords().size());
        for (KnowledgeDocDO row : page.getRecords()) {
            bos.add(knowledgeConvert.toBO(row));
        }
        return new PageResult<>(bos, page.getTotal(), pageNo, pageSize);
    }

    @Override
    public long countPrivateByOwner(Integer userId) {
        if (userId == null) {
            return 0L;
        }
        // 口径：我名下所有私有库里的文档（含停用的库），不再看 doc.scope。
        // 含停用库是有意的：否则"建库→传满→停用→再建库"能绕过上传配额。
        List<Long> privateKbIds = knowledgeBaseService.privateKbIdsOf(userId);
        if (privateKbIds.isEmpty()) {
            return 0L;
        }
        Long n = docMapper.selectCount(new LambdaQueryWrapper<KnowledgeDocDO>()
                .in(KnowledgeDocDO::getKbId, privateKbIds));
        return n == null ? 0L : n;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunkDO>().eq(KnowledgeChunkDO::getDocId, id));
        docMapper.deleteById(id);
        log.info("知识库账本已删除: id={}", id);
    }

    @Override
    public Map<String, Object> stats(Integer ownerUserId) {
        LambdaQueryWrapper<KnowledgeDocDO> qw = new LambdaQueryWrapper<>();
        // 2026-12-01：从「自己的 + scope=shared」改为「我能看到的库」，
        // 与列表 / 归类 / 检索完全同口径。库停用 → 这里的数字跟着减，不会出现两套账。
        if (ownerUserId != null) {
            List<Long> ledgerKbIds = knowledgeBaseService.visibleKbIdsIncludeDisabled(ownerUserId, false);
            if (ledgerKbIds.isEmpty()) {
                return toStatsMap(List.of());
            }
            qw.in(KnowledgeDocDO::getKbId, ledgerKbIds);
        }
        return toStatsMap(docMapper.selectList(qw));
    }

    /** 把一批文档汇总成统计口径的 Map（文档数 / 成败 / 块数 / 字数）。 */
    private static Map<String, Object> toStatsMap(List<KnowledgeDocDO> docs) {
        int total = docs.size();
        int success = 0;
        int failed = 0;
        int processing = 0;
        int chunks = 0;
        long chars = 0;
        for (KnowledgeDocDO d : docs) {
            if (KnowledgeDocDO.STATUS_SUCCESS.equals(d.getStatus())) {
                success++;
            } else if (KnowledgeDocDO.STATUS_FAILED.equals(d.getStatus())) {
                failed++;
            } else {
                processing++;
            }
            chunks += d.getChunkCount() == null ? 0 : d.getChunkCount();
            chars += d.getCharCount() == null ? 0 : d.getCharCount();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docCount", total);
        result.put("successCount", success);
        result.put("failedCount", failed);
        result.put("processingCount", processing);
        result.put("chunkCount", chunks);
        result.put("charCount", chars);
        return result;
    }

    @Override
    public List<String> listCategories(Integer ownerUserId) {
        LambdaQueryWrapper<KnowledgeDocDO> qw = new LambdaQueryWrapper<>();
        qw.select(KnowledgeDocDO::getCategory).isNotNull(KnowledgeDocDO::getCategory);
        // 与列表 / 统计同口径：按可见库过滤，不看 doc.scope
        if (ownerUserId != null) {
            List<Long> ledgerKbIds = knowledgeBaseService.visibleKbIdsIncludeDisabled(ownerUserId, false);
            if (ledgerKbIds.isEmpty()) {
                return List.of();
            }
            qw.in(KnowledgeDocDO::getKbId, ledgerKbIds);
        }
        return docMapper.selectList(qw).stream()
                .map(KnowledgeDocDO::getCategory)
                .filter(StringUtils::hasText)
                .distinct()
                .sorted()
                .toList();
    }

    // ---------------------------------------------------------------- 内部工具

    /** BO → DO（只搬需要落库的字段；id 为空表示新增）。 */
    private static KnowledgeDocDO toDO(KnowledgeDocBO bo) {
        KnowledgeDocDO row = new KnowledgeDocDO();
        row.setId(bo.getId());
        // kbId 为空时落默认库：存量调用方（抓取、导入、老上传）都还没传这个参数
        row.setKbId(bo.getKbId() == null ? KnowledgeDocBO.DEFAULT_KB_ID : bo.getKbId());
        row.setContentHash(bo.getContentHash());
        row.setHashVersion(bo.getHashVersion());
        row.setTitle(bo.getTitle());
        row.setCategory(bo.getCategory());
        row.setDeclaredType(bo.getDeclaredType());
        row.setDocType(bo.getDocType());
        row.setScope(bo.getScope());
        row.setSourceType(bo.getSourceType());
        row.setFileName(bo.getFileName());
        row.setFilePath(bo.getFilePath());
        row.setUrl(bo.getUrl());
        row.setPublishDate(bo.getPublishDate());
        row.setCharCount(bo.getCharCount() == null ? 0 : bo.getCharCount());
        row.setChunkCount(bo.getChunkCount() == null ? 0 : bo.getChunkCount());
        row.setStatus(bo.getStatus());
        row.setErrorMsg(bo.getErrorMsg());
        row.setUserId(bo.getUserId());
        return row;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** 日志里只打印哈希前 8 位，避免刷屏。 */
    private static String brief(String hash) {
        if (hash == null) {
            return "";
        }
        return hash.length() > 8 ? hash.substring(0, 8) : hash;
    }
}