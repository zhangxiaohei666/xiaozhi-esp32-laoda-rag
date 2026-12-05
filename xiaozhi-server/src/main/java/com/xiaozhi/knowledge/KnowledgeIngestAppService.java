package com.xiaozhi.knowledge;

import com.xiaozhi.ai.rag.DocumentFormats;
import com.xiaozhi.ai.rag.DocumentIngestService;
import com.xiaozhi.ai.rag.KnowledgeChunker;
import com.xiaozhi.ai.rag.QdrantRagService;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.common.model.bo.KnowledgeChunkBO;
import com.xiaozhi.common.model.bo.KnowledgeDetailBO;
import com.xiaozhi.common.model.bo.KnowledgeDocBO;
import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import com.xiaozhi.knowledge.service.KnowledgeDocService;
import com.xiaozhi.knowledge.service.KnowledgeOriginalFiles;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库应用服务：把「待入库文件 → 解析切块向量化 → 回写账本（+ 失败补偿）」串成一条链。
 *
 * <h3>为什么编排放在 server 模块</h3>
 * 它同时依赖 xiaozhi-ai（{@link DocumentIngestService}、{@link QdrantRagService}）与
 * xiaozhi-service（账本、鉴权、待入库文件），只有 server 模块能同时看到这两边。
 *
 * <h3>一致性：状态机 + 幂等补偿，不是数据库事务</h3>
 * Qdrant 是外部系统，数据库事务回滚不了它，所以：
 * <pre>
 * ① 找到或创建账本记录（status=processing）
 * ② 原文落盘（promote 返回相对路径）
 * ③ 解析 / 切块 / embedding / 写 Qdrant
 * ④ 成功：写分块目录 + 更新 status=success
 *    失败：status=failed + errorMsg，并按 id 删掉 Qdrant 里可能写入的残留（幂等）
 * </pre>
 *
 * <h3>2026-11-01 重构：身份与指纹分离</h3>
 * <ul>
 *   <li><b>id</b>（自增）是身份，向量库与分块表都用它关联，永不变</li>
 *   <li><b>contentHash</b> 是内容指纹，只依赖内容，用于去重</li>
 *   <li>同一用户重复上传同一内容 → 复用同一个 id（{@link KnowledgeDocService#resetToProcessing}），
 *       不会变成两条文档</li>
 *   <li>成功落盘路径以<b>相对路径</b>写进账本，换机器/换系统不用改数据</li>
 * </ul>
 *
 * <h3>2026-11-03 分层修正</h3>
 * 本类<b>不再引用任何 DO</b>（{@code KnowledgeDocDO} / {@code KnowledgeChunkDO}），只与 BO 打交道。
 * 持久化形状（表字段、自增策略）由 service 模块内部负责；
 * 第三方 SDK（{@code org.springframework.ai.vectorstore}）也收进了 {@link QdrantRagService}。
 * 这样本类只剩"编排"，不掺表结构与 SDK 细节。
 */
@Slf4j
@Service
public class KnowledgeIngestAppService {

    /** 私人资料份数上限（只限普通用户的 private 文档；管理员与 shared 不限，拦截点在落盘之前）。 */
    static final int MAX_PRIVATE_DOCS = 20;

    @Resource
    private KnowledgeOriginalFiles originalFiles;

    @Resource
    private DocumentIngestService documentIngestService;

    @Resource
    private KnowledgeDocService knowledgeDocService;

    @Resource
    private KnowledgeAccessGuard knowledgeAccessGuard;

    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    @Resource
    private QdrantRagService qdrantRagService;

    /**
     * 上传并入库：一次请求完成"校验 → 落账 → 原文落盘 → 解析切块向量化 → 回写账本"。
     *
     * <p><b>执行顺序以方法体里的行内标号 ①~⑦ 为准，这里不再复述一遍。</b>
     * 以前 javadoc 自列过一份步骤清单、代码里另有一套标号，改代码时只动一处，
     * 两套编号就会指不同的事 —— 上次重写时确实踩到了：javadoc 列的项数和代码标号对不上。
     * 只有两处顺序上的取舍需要单独讲清楚：
     * <ul>
     *   <li><b>scope 权限校验要早</b>：它在 ① 之后、② 之前 —— 没权限的请求
     *       不该在磁盘上留下任何东西</li>
     *   <li><b>原文落盘（⑤）放在解析（③）之后</b>：那时已确认文件能解析，
     *       落盘失败不会留下垃圾</li>
     * </ul>
     *
     * <p><b>失败语义</b>：⑥ 起任一步失败（包含 ⑦ 写分块目录与置 success），都执行
     * {@code markFailed} + 按 docId 删向量 + 删刚落盘的原文，然后把原始异常抛出去，
     * 不留半截状态。
     *
     * <p><b>唯一被允许降级的是 ⑤ 落盘失败</b>：记 error 后继续入库 ——
     * 用户能查能用，只是这篇以后无法重建索引（换 embedding 模型、改切块规则时会缺原文）。
     *
     * <p><b>历史说明</b>：这里原本写着一大段"失败后能不能用原 fileId 重试"的推演。
     * 那个机制（两步式上传 + {@code .pending} 暂存 + {@code promote()}）已在
     * 2026-11-11 的一步式重构中<b>整体删除</b>（提交 {@code e65d0b9}），
     * fileId 与 promote 都不再存在，现在传进来的就是文件字节本身。
     *
     * @param fileName 原始文件名（展示与落盘都用它）
     * @param content  文件字节（≤ 20MB，调用方已在内存里读好）
     * @param req      归类 / 可见性 / 原文链接 / 发布日期（可空）
     * @param userId   归属人（<b>调用方从会话取，不能来自请求体</b>）
     * @return id、标题、字数、块数、状态
     */
    public Map<String, Object> create(String fileName, byte[] content, KnowledgeCreateReq req, Integer userId) {
        KnowledgeCreateReq request = req == null ? new KnowledgeCreateReq() : req;

        // ① 校验内容与格式。纯内存判断，不产生任何副作用 ——
        //    格式白名单来自 ai 层的 DocumentFormats（全项目唯一事实来源），
        //    上传侧不再自己维护一份拷贝：以后加 PDF/Word 只改那里，这里自动放开。
        DocumentFormats.assertAcceptable(fileName, content == null ? 0 : content.length);

        int ownerId = userId == null ? 0 : userId;

        // ①' 落到哪个库 + 第 3 层鉴权（2026-12-01）
        //
        //   - 请求指定了 kbId → 库必须存在且启用，再由 assertCanWriteKb 判"我能不能写"。
        //     普通用户写公共库会被拦（否则上传接口一收 kbId，就成了"把私人文件塞进公共库"的洞）。
        //   - 没指定 → 管理员落默认公共库；普通用户落自己的「我的私人资料」，没有就自动建。
        //     旧前端与抓取脚本都不知道 kbId，必须给他们一条能走通的路，否则会 403。
        //
        //   ⚠️ scope 从此由库决定，request.scope 不再参与任何判断。
        //      文档表上的 scope 列降级为冗余展示，写入时跟着库走一遍，避免列表页显示空白。
        KnowledgeBaseBO kb = resolveTargetKb(request.getKbId(), ownerId);
        knowledgeAccessGuard.assertCanWriteKb(kb, userId);

        long kbId = kb.getId();
        String scope = kb.sharedScope() ? KnowledgeDocBO.SCOPE_SHARED : KnowledgeDocBO.SCOPE_PRIVATE;

        // ② 内容指纹（与身份无关，只由内容决定）
        String contentHash = DocumentIngestService.computeContentHash(content);

        // ②' 私人资料配额：只限普通用户，管理员与公共库不限。
        //     同一内容重传走"复用已有记录"，不算新增，必须先查一次；否则用户在 20 份时
        //     连改个归类都传不上去。
        if (!knowledgeAccessGuard.isAdmin()
                && !kb.sharedScope()
                && knowledgeDocService.findByKbAndHash(kbId, contentHash) == null
                && knowledgeDocService.countPrivateByOwner(ownerId) >= MAX_PRIVATE_DOCS) {
            throw new IllegalArgumentException(
                "私人资料最多 " + MAX_PRIVATE_DOCS + " 份，请先删除不用的资料");
        }

        // ③ 解析文件头部元信息（抓取脚本会把「来源栏目/发布日期/原文链接」写在 md 头部）。
        //    必须在写账本之前解析：否则抓取脚本不传参数时，Qdrant payload 有值、
        //    MySQL 账本却是空，两边对不上。
        DocumentIngestService.HeaderInfo header = parseHeaderOf(content);

        // ④ 找到或创建账本记录，拿到 docId（磁盘文件名要用它做前缀）
        Long docId = resolveDocId(kbId, ownerId, contentHash, fileName, request, scope, header);

        // ⑤ 原文落盘（按 scope 分目录：private/ 与 shared/，老文件留在根下由 resolve 回退兼容）。
        //    2026-11-30 M1 改为**失败即阻断**：原文是换 embedding 模型 / 改切块规则时唯一的
        //    无损重建源，Qdrant 里的 payload.doc_content 只是分块有损副本。
        //    静默降级会让用户以为"传成功了"，直到某天要重建才发现重建不出来。
        //    此时尚未写任何向量（第 ⑥ 步才开始），拒绝不会破坏线上已有数据。
        KnowledgeDocBO existing = knowledgeDocService.get(docId);
        String previousPath = existing == null ? "" : existing.getFilePath();
        String storedPath;
        try {
            storedPath = originalFiles.saveInKb(fileName, content, docId, kbId);
        } catch (Exception e) {
            log.error("原文落盘失败，已阻断入库: docId={}, 文件={}, 原因={}", docId, fileName, e.getMessage());
            knowledgeDocService.markFailed(docId, "原文落盘失败：" + e.getMessage());
            throw new OperationFailedException("原文保存失败，未入库：" + e.getMessage(), e);
        }
        // 换库（本期不做，但路径规则已改成 kb-<id>/）会写到另一个目录，旧副本必须删掉，
        // 否则一份资料在两个库目录下各留一份，重建时会被灌两次。
        //
        // ⚠️ 必须比**解析后的绝对路径**，不能只比字符串（2026-11-30 重入库实测踩到）：
        //    账本里旧路径是根相对的 "76-x.md"，新路径是 "private/76-x.md"，字符串不等；
        //    但若根下那份已经被搬走，resolve 的回退查找会在 private/ 命中**刚写入的新文件**，
        //    于是"删旧副本"删掉的是新副本本身 —— 4 篇私人资料原文当场消失。
        if (StringUtils.hasText(previousPath) && !previousPath.equals(storedPath)) {
            java.nio.file.Path oldAbs = originalFiles.resolve(previousPath);
            java.nio.file.Path newAbs = originalFiles.resolve(storedPath);
            if (oldAbs != null && !oldAbs.equals(newAbs)) {
                originalFiles.delete(previousPath);
            } else {
                log.info("旧路径 {} 与新路径 {} 指向同一文件，跳过删除", previousPath, storedPath);
            }
        }

        // ⑥ 解析 → 切块 → 向量化 → 写 Qdrant
        //    2026-12-01：切法跟着库走。库的 chunkMethod 决定用 AUTO 还是 OVERLAP（旧值 NAIVE 等价），
        //    这是"切法挂在库上"的开关点——在此之前该字段只存不读。
        DocumentIngestService.IngestOptions options = new DocumentIngestService.IngestOptions(
                docId, contentHash, storedPath,
                request.getUrl(), userId, scope, request.getCategory(), request.getPublishDate(), kbId,
                kb.getChunkMethod(), request.getDocType());
        DocumentIngestService.IngestResult result;
        try {
            result = documentIngestService.ingest(fileName, content, options);
        } catch (Exception e) {
            // 失败补偿（2026-11-30 M1 收窄）：**只记账本失败，不删向量、不删原文**。
            //
            // 旧写法是 markFailed → deleteByDocId → originalFiles.delete 三步全删。
            // 重建（同一 docId 重传）失败时，这三步会把这篇文档的**全部副本**清空：
            // 向量连同 payload.doc_content 一起没了，磁盘原文也被删——而 rebuild 脚本
            // 上传的就是磁盘原文件本身，等于把唯一无损源删掉，69 篇一次跑错就再也回不来。
            //
            // 保留原文 = 天然回滚点：解析/切块/规模闸阶段的失败完全不碰向量，线上继续用旧块；
            // 写入中途失败时旧向量可能已清，但磁盘原文还在，重传即可恢复。
            // 真正要清理时走删除文档接口（那里是用户显式意图）。
            knowledgeDocService.markFailed(docId, e.getMessage());
            log.error("入库失败，已保留原有向量与原文以便回滚: docId={}, 文件={}, 原因={}",
                    docId, fileName, e.getMessage());
            throw new OperationFailedException("入库失败：" + e.getMessage(), e);
        }

        // ⑦ 成功：写分块目录 + 更新账本
        knowledgeDocService.replaceChunks(docId, buildChunkRows(result, docId));
        knowledgeDocService.markSuccess(docId, result.charCount(), result.chunkCount(), storedPath, result.docType());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", docId);
        data.put("contentHash", contentHash);
        data.put("title", result.title());
        data.put("charCount", result.charCount());
        data.put("chunkCount", result.chunkCount());
        data.put("scope", scope);
        data.put("status", KnowledgeDocBO.STATUS_SUCCESS);
        return data;
    }

    /**
     * 按 docId 重建：读磁盘原文 → 重新切块 → 换向量与分块目录。
     *
     * <p><b>与 {@link #create} 的唯一区别就是"不落盘、不删原文、不新建账本记录"。</b>
     * 跳过 ①②③④⑤ 五步，直接从账本取原文路径读字节，只做 ⑥⑦。
     *
     * <p>为什么必须单开一条路：重建走上传时，第 ⑤ 步会按 docId 重写一份原文，
     * 再拿"解析后的绝对路径"比新旧决定要不要删旧副本。原文内容不变时这一步
     * 恰好写回同一路径同一字节，所以"看起来没事"——<b>但那是碰巧，不是设计</b>。
     * 哪天重建时改了标题或补了来源行，就会真的走进落盘与删旧副本分支。
     *
     * <p>换 embedding 模型、改切块规则后应该用它，而不是把 73 篇原文重传一遍。
     *
     * <p><b>失败语义与 create 第 ⑥ 步一致</b>：只 {@code markFailed}，不删向量、不删原文。
     * 原文是唯一无损源，重建失败后修好代码再调一次即可。
     *
     * @param docId 账本主键
     * @return 与上传同构的结果（id / title / charCount / chunkCount / status / costMs）
     */
    public Map<String, Object> reindex(Long docId) {
        KnowledgeDocBO doc = knowledgeDocService.get(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在: " + docId);
        }
        // 与删除同一套权限：自己传的私有件、或管理员管公共件
        knowledgeAccessGuard.assertCanModify(doc, knowledgeAccessGuard.currentUserId());

        String filePath = doc.getFilePath();
        if (!StringUtils.hasText(filePath)) {
            throw new OperationFailedException("该文档没有原文路径，无法重建: docId=" + docId);
        }
        java.nio.file.Path absolute = originalFiles.resolve(filePath);
        if (absolute == null || !java.nio.file.Files.isReadable(absolute)) {
            throw new OperationFailedException(
                    "原文不存在或不可读，无法重建: docId=" + docId + ", path=" + filePath);
        }

        byte[] content;
        try {
            content = java.nio.file.Files.readAllBytes(absolute);
        } catch (Exception e) {
            throw new OperationFailedException("读取原文失败：" + e.getMessage(), e);
        }

        // 指纹、归类、可见性、归属、库号全部沿用账本，不重算 —— 重算是上传的职责
        //
        // ⚠️ 2026-12-01 修：这里原来用 8 参构造，kbId 会走兼容构造的默认值 1。
        //    后果是**重建一篇私人库（kb-2）的文档时，payload 里的 kb_id 被写成 1**，
        //    那篇私人资料的分块就变成公共库的分块，所有用户都能检索到 —— 直接泄露。
        //    重建必须显式带上 doc.getKbId()，不能依赖默认值。
        //
        // 切法同理：重建要按**文档所属库**的 chunkMethod 切，不能按默认库。
        // 库被删或查不到时传 null（切块器按 AUTO 处理），不会因缺库而失败。
        //
        // 形态（2026-12-02）：沿用账本里**用户当时选的** declaredType，不能重新自动判定——
        // 重切是"按用户上次的选择再跑一遍"，不是"重新猜一次"。用户没选过则为 null，
        // 此时自然会回到自动判定，行为与改造前一致。
        //
        // ⚠️ 2026-12-03 修：kbId 为空**必须拒绝重建**，不许兜底成公共库 1。
        //    兜底会把私人资料的分块写成公共库分块，所有用户都能检索到 —— 那是泄露。
        //    正常上传已由 resolveTargetKb 保证库号非空，这里为空说明账本本身有问题，
        //    宁可让用户看到"重建失败"，也不能悄悄写错库。
        if (doc.getKbId() == null) {
            throw new OperationFailedException(
                    "该文档没有所属库，拒绝重建（避免写进公共库）: docId=" + docId);
        }
        long docKbId = doc.getKbId();
        KnowledgeBaseBO docKb = knowledgeBaseService.get(docKbId);
        String chunkMethod = docKb == null ? null : docKb.getChunkMethod();
        DocumentIngestService.IngestOptions options = new DocumentIngestService.IngestOptions(
                docId, doc.getContentHash(), filePath,
                doc.getUrl(), doc.getUserId(), doc.getScope(), doc.getCategory(),
                doc.getPublishDate() == null ? null : doc.getPublishDate().toString(),
                docKbId, chunkMethod, doc.getDeclaredType());

        long begin = System.nanoTime();
        DocumentIngestService.IngestResult result;
        try {
            result = documentIngestService.ingest(doc.getFileName(), content, options);
        } catch (Exception e) {
            knowledgeDocService.markFailed(docId, e.getMessage());
            log.error("重建失败，已保留原有向量与原文: docId={}, 文件={}, 原因={}",
                    docId, doc.getFileName(), e.getMessage());
            throw new OperationFailedException("重建失败：" + e.getMessage(), e);
        }

        knowledgeDocService.replaceChunks(docId, buildChunkRows(result, docId));
        // 第四个参数传账本原路径：重建不落盘，路径不会变
        knowledgeDocService.markSuccess(docId, result.charCount(), result.chunkCount(), filePath, result.docType());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", docId);
        data.put("contentHash", doc.getContentHash());
        data.put("title", result.title());
        data.put("charCount", result.charCount());
        data.put("chunkCount", result.chunkCount());
        data.put("scope", doc.getScope());
        data.put("costMs", DateUtils.elapsedMillis(begin));
        data.put("status", KnowledgeDocBO.STATUS_SUCCESS);
        return data;
    }

    /**
     * 决定这次上传落到哪个库。
     *
     * <p>三条路：
     * <ol>
     *   <li>请求带了 {@code kbId} → 用指定的库（存在性与启用状态由 {@code assertEnabled} 保证，
     *       写权限由调用方的 {@code assertCanWriteKb} 判）</li>
     *   <li>没带 + 管理员 → 默认库「校园公共资料」（{@code id=1}）</li>
     *   <li>没带 + 普通用户 → 自己的「我的私人资料」，没有就自动建</li>
     * </ol>
     *
     * <p>第 3 条是<b>兼容旧前端的兜底</b>：不加它的话，普通用户上传会因为
     * "没指定库 → 落到公共库 → 只有管理员能写公共库"而突然 403。
     */
    private KnowledgeBaseBO resolveTargetKb(Long requestedKbId, int ownerId) {
        if (requestedKbId != null) {
            return knowledgeBaseService.assertEnabled(requestedKbId);
        }
        if (knowledgeAccessGuard.isAdmin()) {
            KnowledgeBaseBO def = knowledgeBaseService.getDefault();
            if (def == null) {
                throw new OperationFailedException("默认知识库不存在，请先执行数据库迁移（V98）");
            }
            return def;
        }
        return knowledgeBaseService.getOrCreatePrivate(ownerId);
    }

    /**
     * 找到或创建账本记录，返回它的 id。
     *
     * <p><b>去重维度是「内容 + 库」，不是「文件名」</b>（唯一键 {@code uk_kb_hash(kbId, contentHash)}，
     * contentHash = sha256(字节数|md5(内容))，不含文件名）。三种情况：
     * <ol>
     *   <li>该库已有<b>同内容</b>文档 → 复用 id，重置为 processing
     *       （原样重传、或只改归类/可见性/文件名时走这条）</li>
     *   <li>没有 → 新建（自增 id 回填到入参对象）。<b>改了正文就属于这一条</b></li>
     *   <li>插入时撞唯一键（并发上传同一文件）→ 重新查一次再复用</li>
     * </ol>
     *
     * <p>⚠️ <b>"改完正文再上传"不等于"替换旧文档"</b>：内容变了 → contentHash 变了 →
     * 查不到旧记录 → 新建一条文档、一个新 docId。旧文档的记录、分块、Qdrant 向量
     * <b>全部原样保留</b>（{@code DocumentIngestService} 里"先清旧向量"那步是按
     * <b>当前 docId</b> 过滤的，新 id 下没有可删的东西）。结果：同一篇资料在库里
     * 存着新旧两版，检索时两版都可能命中。要真正替换，必须先删旧文档再上传。
     */
    private Long resolveDocId(long kbId, int ownerId, String contentHash, String fileName,
                              KnowledgeCreateReq req, String scope,
                              DocumentIngestService.HeaderInfo header) {
        KnowledgeDocBO existing = knowledgeDocService.findByKbAndHash(kbId, contentHash);
        if (existing != null) {
            knowledgeDocService.resetToProcessing(withMeta(existing.getId(), kbId, contentHash, ownerId,
                    fileName, req, scope, header));
            return existing.getId();
        }

        KnowledgeDocBO doc = withMeta(null, kbId, contentHash, ownerId, fileName, req, scope, header);
        try {
            knowledgeDocService.insertProcessing(doc);
            return doc.getId();
        } catch (DuplicateKeyException e) {
            // 并发：另一个请求刚插进去同一份内容 → 重查并复用
            KnowledgeDocBO again = knowledgeDocService.findByKbAndHash(kbId, contentHash);
            if (again == null) {
                throw new OperationFailedException("入库时发生并发冲突且无法定位已有记录，请重试", e);
            }
            log.info("并发重复上传，复用已有记录: id={}", again.getId());
            knowledgeDocService.resetToProcessing(withMeta(again.getId(), kbId, contentHash, ownerId,
                    fileName, req, scope, header));
            return again.getId();
        }
    }

    /**
     * 组装「要落账的文档元信息」。
     *
     * <p>只填用户这次提交能决定的字段；status / 字数 / 块数这些由 service 层按流程自己维护，
     * 编排层不去猜。
     */
    private static KnowledgeDocBO withMeta(Long id, long kbId, String contentHash, int ownerId,
                                           String fileName, KnowledgeCreateReq req, String scope,
                                           DocumentIngestService.HeaderInfo header) {
        KnowledgeDocBO doc = new KnowledgeDocBO();
        doc.setId(id);
        doc.setKbId(kbId);
        doc.setContentHash(contentHash);
        doc.setHashVersion(KnowledgeDocBO.HASH_VERSION_CURRENT);
        doc.setTitle(stripExtension(fileName));
        doc.setCategory(blankTo(req.getCategory(), header.category()));
        // 用户声明的形态（2026-12-02）：规范化成枚举名后存；不合法或没传一律 null（自动判定）
        doc.setDeclaredType(normalizeDocType(req.getDocType()));
        doc.setScope(scope);
        doc.setSourceType(resolveSourceType(req.getSourceType()));
        doc.setFileName(fileName);
        doc.setUrl(blankTo(req.getUrl(), header.url()));
        doc.setPublishDate(parseDate(blankTo(req.getPublishDate(), header.publishDate())));
        doc.setUserId(ownerId);
        return doc;
    }

    /**
     * 把前端传来的形态名规范化成枚举名（大写）；空 / 未知一律返回 null（= 自动判定）。
     *
     * <p>不抛异常：用户手里是文件、不是枚举名，传脏了不该让上传失败——
     * 交给切块器按自动处理即可。
     */
    private static String normalizeDocType(String raw) {
        KnowledgeChunker.DocType type = KnowledgeChunker.DocType.parse(raw);
        return type == null ? null : type.name();
    }

    /**
     * 删除一份资料：Qdrant → 磁盘原文 → 账本。
     *
     * <p>三步都幂等，中途失败可以再点一次删除，不会残留半截状态。
     *
     * <p><b>Qdrant 这一步必须检查结果</b>：向量没删掉就把账本删了，
     * 那份资料还会被检索命中 —— 等于"删了但没删干净"，属于隐私事故。
     * 此时直接报错让用户重试，比静默成功安全。
     */
    public void delete(Long id, Integer userId) {
        KnowledgeDocBO doc = knowledgeDocService.get(id);
        if (doc == null) {
            throw new ResourceNotFoundException("文档不存在");
        }
        // 第 3 层鉴权：本人或管理员
        knowledgeAccessGuard.assertCanModify(doc, userId);

        // ② Qdrant（先做可重试的外部动作）
        // ⚠️ RAG 未启用时本来就没有向量可删，deleteByDocId 也返回 false，
        //    这种情况不能当成删除失败，所以先用 isEnabled() 区分开。
        if (qdrantRagService.isEnabled() && !qdrantRagService.deleteByDocId(id)) {
            throw new OperationFailedException(
                    "向量库删除失败，该资料仍可能被检索到。请稍后重试（Qdrant 可能暂时不可用）");
        }
        // ③ 磁盘原文（文件不在也不算失败）
        originalFiles.delete(doc.getFilePath());
        // ④ 账本
        knowledgeDocService.delete(id);
        log.info("知识库文档已删除: id={}, 标题={}", id, doc.getTitle());
    }

    /** 文档详情（含分块目录，不含正文）。 */
    public KnowledgeDetailBO detail(Long id, Integer userId) {
        KnowledgeDocBO doc = knowledgeDocService.get(id);
        knowledgeAccessGuard.assertCanSee(doc, userId);

        KnowledgeDetailBO detail = new KnowledgeDetailBO();
        detail.setDoc(doc);
        detail.setChunks(knowledgeDocService.listChunks(id));
        return detail;
    }

    // ---------- 内部工具 ----------

    /** 由入库结果生成分块目录（**不含正文**，正文只存在 Qdrant 与磁盘原文里）。 */
    private List<KnowledgeChunkBO> buildChunkRows(DocumentIngestService.IngestResult result, Long docId) {
        List<DocumentIngestService.Chunk> chunks = result.chunks();
        List<KnowledgeChunkBO> rows = new ArrayList<>(chunks == null ? 0 : chunks.size());
        if (chunks == null) {
            return rows;
        }
        for (int i = 0; i < chunks.size(); i++) {
            DocumentIngestService.Chunk chunk = chunks.get(i);
            KnowledgeChunkBO row = new KnowledgeChunkBO();
            row.setDocId(docId);
            row.setChunkIndex(i);
            // 标题路径与字数都取切块时的真实值，不填占位符
            row.setHeading(chunk.heading());
            row.setCharCount(chunk.text() == null ? 0 : chunk.text().length());
            rows.add(row);
        }
        return rows;
    }

    private static LocalDate parseDate(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            log.debug("publishDate 格式不对，忽略: {}", value);
            return null;
        }
    }

    /**
     * 从原始字节解析文件头部元信息。
     *
     * <p>用 UTF-8 解码；解码异常就当作没有头部（返回全空），不让编码问题挡住入库。
     * 抓取脚本产出的都是 UTF-8 md，这条路覆盖绝大多数情况。
     */
    private static DocumentIngestService.HeaderInfo parseHeaderOf(byte[] content) {
        try {
            return DocumentIngestService.parseHeader(new String(content, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new DocumentIngestService.HeaderInfo("", "", "");
        }
    }

    /** 取第一个非空白值；都为空返回 null（账本里该列可空，不要塞空串）。 */
    private static String blankTo(String preferred, String fallback) {
        if (StringUtils.hasText(preferred)) {
            return preferred.trim();
        }
        if (StringUtils.hasText(fallback)) {
            return fallback.trim();
        }
        return null;
    }

    /**
     * 归一化来源类型：只认 upload / scrape / import 三个值，其他（含空）一律按 upload。
     *
     * <p>为什么不直接信前端传的值：这列进了统计与筛选，
     * 允许任意字符串会让前端一个拼写错误就产生一个新的"来源"分类。
     */
    private static String resolveSourceType(String raw) {
        if (!StringUtils.hasText(raw)) {
            return KnowledgeDocBO.SOURCE_UPLOAD;
        }
        String value = raw.trim().toLowerCase();
        return switch (value) {
            case KnowledgeDocBO.SOURCE_SCRAPE -> KnowledgeDocBO.SOURCE_SCRAPE;
            case KnowledgeDocBO.SOURCE_IMPORT -> KnowledgeDocBO.SOURCE_IMPORT;
            default -> KnowledgeDocBO.SOURCE_UPLOAD;
        };
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}