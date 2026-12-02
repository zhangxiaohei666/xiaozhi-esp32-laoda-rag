package com.xiaozhi.knowledge;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.xiaozhi.ai.rag.DocumentFormats;
import com.xiaozhi.ai.rag.DocumentIngestService;
import com.xiaozhi.ai.rag.QdrantRagService;
import com.xiaozhi.ai.rag.RetrievalService;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.common.model.bo.KnowledgeDocBO;
import com.xiaozhi.common.model.resp.KnowledgeBaseResp;
import com.xiaozhi.common.model.resp.KnowledgeCreateResultResp;
import com.xiaozhi.common.model.resp.KnowledgeDetailResp;
import com.xiaozhi.common.model.resp.KnowledgeDocResp;
import com.xiaozhi.common.model.resp.KnowledgePingPublicResp;
import com.xiaozhi.common.model.resp.KnowledgePingResp;
import com.xiaozhi.common.model.resp.KnowledgeSearchResp;
import com.xiaozhi.common.model.resp.KnowledgeStatsResp;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.knowledge.convert.KnowledgeConvert;
import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import com.xiaozhi.knowledge.service.KnowledgeDocService;
import com.xiaozhi.server.web.BaseController;
import com.xiaozhi.user.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库（RAG）业务接口。
 *
 * <h3>接口分工</h3>
 * <pre>
 * 入库：    POST /api/knowledge/documents      （本类，multipart：文件 + 元信息；
 *                                               校验权限 → 落账 → 原文落盘 → 解析向量化）
 * 管理：    GET/DELETE /api/knowledge/documents[/{docId}]、/stats、/categories
 * 调试：    GET /api/knowledge/ping、/search
 * </pre>
 *
 * <h3>三层鉴权</h3>
 * <ol>
 *   <li>登录：Sa-Token 拦截器统一 {@code StpUtil.checkLogin()}</li>
 *   <li>功能：方法上的 {@code @SaCheckPermission("system:knowledge:api:*")}</li>
 *   <li>数据：{@link KnowledgeAccessGuard}（本人 / 共享 / 管理员），逻辑不写在本类里</li>
 * </ol>
 *
 * <p>归属人一律从会话取（{@code knowledgeAccessGuard.currentUserId()}），**不接受请求体传 userId**。
 */
@RestController
@RequestMapping("/api/knowledge")
@Tag(name = "知识库", description = "RAG 知识库：文档入库、列表、删除、检索调试")
public class KnowledgeController extends BaseController {

    @Resource
    private QdrantRagService qdrantRagService;

    @Resource
    private DocumentIngestService documentIngestService;

    @Resource
    private RetrievalService retrievalService;

    @Resource
    private KnowledgeDocService knowledgeDocService;

    @Resource
    private KnowledgeAccessGuard knowledgeAccessGuard;

    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    @Resource
    private KnowledgeIngestAppService knowledgeIngestAppService;

    @Resource
    private UserService userService;

    /** BO → Resp 转换：Controller 出参一律是 Resp，DO/BO 不出 web 层。 */
    @Resource
    private KnowledgeConvert knowledgeConvert;

    // ==================== 连通性自检 ====================

    /**
     * RAG 连通性自检。
     *
     * <p><b>分级返回</b>：管理员拿到完整诊断（Qdrant 地址、集合名、点数、embedding 配置、
     * 异常摘要），用于排障；普通用户只拿到「可用 / 不可用」，不暴露任何内部地址、
     * 集合名或异常栈。
     *
     * @return 管理员：各环节状态；普通用户：{@code available + message}
     */
    @GetMapping("/ping")
    @ResponseBody
    @SaCheckLogin
    @Operation(summary = "RAG 连通性自检", description = "管理员返回完整诊断；普通用户只返回可用状态")
    public ApiResponse<?> ping() {
        Map<String, Object> data = qdrantRagService.ping();
        if (knowledgeAccessGuard.isAdmin()) {
            return ApiResponse.success(toPingResp(data));
        }
        return ApiResponse.success(toPublicPingResp(data));
    }

    // ==================== 入库（一步式：上传 + 解析入库） ====================

    /**
     * 上传一份资料并入库 —— 一步搞定，不需要先"上传到暂存区"再"提交入库"。
     *
     * <p>流程（顺序是设计的一部分，别随手调换）：
     * <ol>
     *   <li>校验文件格式与大小（纯内存，无副作用）</li>
     *   <li>校验 scope 权限 —— <b>在落盘之前</b>，没权限的请求不该在磁盘留东西</li>
     *   <li>算内容指纹、解析文件头部元信息</li>
     *   <li>落账 processing，拿到 docId</li>
     *   <li>原文落盘（失败只降级，不阻断入库）</li>
     *   <li>解析 → 切块 → 向量化 → 写 Qdrant → 写分块目录 → 账本置 success
     *       （失败则 failed + 补偿删向量与刚落的原文）</li>
     * </ol>
     *
     * <p>为什么合并成一个请求：拆分那版的三个理由（鉴权与传输解耦、可复用、失败免重传）
     * 实测一个都没兑现 —— 第一步照样写磁盘且只校验登录、复用没落地、
     * 失败后原文已被搬走必须重传。合并后不再有暂存目录与 fileId，也就没有"孤儿待入库文件"。
     *
     * @param file        文档文件（txt / md / markdown，≤ 20MB）
     * @param category    归类（可空；空则用文件头部解析出的「来源栏目」）
     * @param scope       private（默认）/ shared（仅管理员可设）
     * @param url         原文链接（可空）
     * @param publishDate 发布日期 yyyy-MM-dd（可空）
     * @param sourceType  来源类型（可空）
     * @return docId、标题、字数、块数、可见性、状态
     */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:upload")
    @Operation(summary = "上传并入库",
            description = "一次请求完成上传与入库。文件格式由 ai 层的 DocumentFormats 统一约束")
    public ApiResponse<KnowledgeCreateResultResp> createDocument(
            @Parameter(description = "文档文件（txt / md / markdown，≤ 20MB）")
            @RequestPart("file") MultipartFile file,
            @Parameter(description = "归类，可空") @RequestParam(required = false) String category,
            @Parameter(description = "目标知识库ID，可空（管理员默认公共库，普通用户默认自己的私有库）")
            @RequestParam(required = false) Long kbId,
            @Parameter(description = "可见性（已废弃，由库决定，传了也不生效）")
            @RequestParam(required = false) String scope,
            @Parameter(description = "原文链接，可空") @RequestParam(required = false) String url,
            @Parameter(description = "发布日期 yyyy-MM-dd，可空")
            @RequestParam(required = false) String publishDate,
            @Parameter(description = "来源类型，可空")
            @RequestParam(required = false) String sourceType,
            @Parameter(description = "资料形态，可空：QA-一问一答 / LAW-分条制度 / TABLE-表格为主 / GENERAL-普通文章；空=自动判定")
            @RequestParam(required = false) String docType) throws Exception {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        // 先按 getSize() 判，再读内容。
        // getBytes() 会把整份文件复制成一个 byte[]，若等读完再在编排层校验，
        // 一个 20~100MB 的请求会先吃掉等量堆内存才被拒 —— 白扛一次 OOM 风险。
        // 注意 getSize() 也是"容器已经收完"之后才有的值：真正"还没收就拒"由
        // KnowledgeUploadSizeFilter 按 Content-Length 在解析前拦一道。两层各管一段。
        DocumentFormats.assertAcceptable(file.getOriginalFilename(), file.getSize());

        KnowledgeCreateReq req = new KnowledgeCreateReq();
        req.setCategory(category);
        // kbId 决定落哪个库，也是 scope 的唯一来源（2026-12-01）；scope 参数不再往下传
        req.setKbId(kbId);
        req.setScope(scope);
        req.setUrl(url);
        req.setPublishDate(publishDate);
        req.setSourceType(sourceType);
        req.setDocType(docType);

        Integer userId = knowledgeAccessGuard.currentUserId();
        // 文件名取原始名（展示与落盘都用它）；内容以字节数组一次性读完，后续全在内存里
        return ApiResponse.success(toCreateResult(
                knowledgeIngestAppService.create(file.getOriginalFilename(), file.getBytes(), req, userId)));
    }

    // ==================== 查询 ====================

    /**
     * 文档列表。
     *
     * <p>非管理员只能看到「自己上传的 + 所有共享的」，管理员看全部。
     *
     * @param pageNo   页码，从 1 开始
     * @param pageSize 每页条数
     * @param category 归类筛选（可空）
     * @param status   状态筛选 processing/success/failed（可空）
     * @param scope    可见性筛选 private/shared（可空）
     * @param keyword  标题或文件名模糊匹配（可空）
     */
    @GetMapping("/documents")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:list")
    @Operation(summary = "文档列表", description = "非管理员返回自己的与共享的文档（共享只读）；管理员返回全部并带归属用户名")
    public ApiResponse<PageResult<KnowledgeDocResp>> listDocuments(
            @Parameter(description = "页码") @RequestParam(value = "pageNo", defaultValue = "1") int pageNo,
            @Parameter(description = "每页条数") @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @Parameter(description = "知识库ID，为空表示不限") @RequestParam(value = "kbId", required = false) Long kbId,
            @Parameter(description = "归类") @RequestParam(value = "category", required = false) String category,
            @Parameter(description = "状态") @RequestParam(value = "status", required = false) String status,
            @Parameter(description = "可见性") @RequestParam(value = "scope", required = false) String scope,
            @Parameter(description = "关键词") @RequestParam(value = "keyword", required = false) String keyword) {

        boolean isAdmin = !knowledgeAccessGuard.needOwnerFilter();
        Integer ownerFilter = isAdmin ? null : knowledgeAccessGuard.currentUserId();
        PageResult<KnowledgeDocResp> result = knowledgeDocService.page(
                Math.max(1, pageNo), Math.min(Math.max(1, pageSize), 200),
                kbId, category, status, scope, keyword, ownerFilter)
                .map(knowledgeConvert::toResp);
        // 库名对所有角色都要填：普通用户也要看出"这篇在公共库还是我的私人库"
        fillKbNames(result.getList());
        // 管理员看到全局列表，补上归属用户名，否则只有 userId 数字无法区分谁传的
        if (isAdmin) {
            fillOwnerNames(result.getList());
        }
        return ApiResponse.success(result);
    }

    /**
     * 填充所属库名。
     *
     * <p>只有 {@code kbId} 时列表只能显示「#7」这种裸 id，用户和管理员都看不出
     * 这篇资料在公共库还是在谁的私有库。库的数量是个位数到十几，逐个走
     * {@link KnowledgeBaseService#get(Long)} 命中库缓存，不构成 N+1 压力。
     */
    private void fillKbNames(List<KnowledgeDocResp> records) {
        for (KnowledgeDocResp record : records) {
            if (record.getKbId() != null) {
                var kb = knowledgeBaseService.get(record.getKbId());
                if (kb != null) {
                    record.setKbName(kb.getName());
                }
            }
        }
    }

    /** 管理员列表填充归属用户名：逐个走 {@link UserService#getBO} 命中用户缓存，数据量小不构成 N+1 压力。 */
    private void fillOwnerNames(List<KnowledgeDocResp> records) {
        for (KnowledgeDocResp record : records) {
            if (record.getUserId() != null) {
                var owner = userService.getBO(record.getUserId());
                if (owner != null) {
                    record.setOwnerName(owner.getUsername());
                }
            }
        }
    }

    /**
     * 文档详情：账本信息 + 分块目录（不含正文，正文在向量库与原文文件里）。
     *
     * <p>无权查看时返回 404 而不是 403 —— 不暴露「这个 id 存在」。
     */
    @GetMapping("/documents/{id}")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:detail")
    @Operation(summary = "文档详情", description = "含分块目录，不含分块正文")
    public ApiResponse<KnowledgeDetailResp> detailDocument(
            @Parameter(description = "文档ID（账本自增主键）") @PathVariable("id") Long id) {
        Integer userId = knowledgeAccessGuard.currentUserId();
        return ApiResponse.success(knowledgeConvert.toResp(knowledgeIngestAppService.detail(id, userId)));
    }

    /** 统计：文档数、成功/失败/处理中、总块数、总字数。非管理员只统计自己有权限看的。 */
    @GetMapping("/stats")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:stats")
    @Operation(summary = "知识库统计")
    public ApiResponse<KnowledgeStatsResp> stats() {
        Integer ownerFilter = knowledgeAccessGuard.needOwnerFilter()
                ? knowledgeAccessGuard.currentUserId() : null;
        return ApiResponse.success(toStatsResp(knowledgeDocService.stats(ownerFilter)));
    }

    /** 已有的归类取值，供前端下拉。 */
    @GetMapping("/categories")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:list")
    @Operation(summary = "归类列表", description = "已入库文档出现过的归类取值")
    public ApiResponse<java.util.List<String>> categories() {
        Integer ownerFilter = knowledgeAccessGuard.needOwnerFilter()
                ? knowledgeAccessGuard.currentUserId() : null;
        return ApiResponse.success(knowledgeDocService.listCategories(ownerFilter));
    }

    // ==================== 知识库（分组） ====================

    /**
     * 我能看到的库列表（<b>含停用库</b>）。
     *
     * <p>管理员 = 全部库；普通用户 = 所有公共库 + 自己名下的库。
     * 每条带 {@code docCount} 与 {@code enabled}：列表页直接显示"N 篇"，
     * 停用的库由前端置灰，用户仍能选中它去重新启用。
     *
     * <p><b>为什么停用库也要返回</b>：停用只是"不参与检索"，库和资料都还在。
     * 不返回的话，用户停用一个库之后就再也找不到它，也就没法恢复。
     * 真正的过滤只做在检索口径（{@code visibleKbIds}）里。
     */
    @GetMapping("/bases")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:list")
    @Operation(summary = "知识库列表", description = "管理员看全部，普通用户看公共库 + 自己名下的库")
    public ApiResponse<List<KnowledgeBaseResp>> listBases() {
        Integer userId = knowledgeAccessGuard.currentUserId();
        boolean admin = knowledgeAccessGuard.isAdmin();
        List<KnowledgeBaseBO> bases = knowledgeBaseService.listVisible(userId, admin);
        List<KnowledgeBaseResp> result = new ArrayList<>(bases.size());
        for (KnowledgeBaseBO kb : bases) {
            result.add(toBaseResp(kb));
        }
        return ApiResponse.success(result);
    }

    /**
     * 建库。
     *
     * <p>普通用户只能建私有库；要建公共库必须是管理员
     * （沿用 {@code assertCanCreateScope}，与旧上传接口同一套判断）。
     */
    @PostMapping("/bases")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:upload")
    @Operation(summary = "建库", description = "普通用户只能建私有库；公共库仅管理员")
    public ApiResponse<KnowledgeBaseResp> createBase(@RequestBody KnowledgeBaseReq req) {
        if (!org.springframework.util.StringUtils.hasText(req.getName())) {
            throw new IllegalArgumentException("库名不能为空");
        }
        Integer userId = knowledgeAccessGuard.currentUserId();
        String scope = org.springframework.util.StringUtils.hasText(req.getScope())
                ? req.getScope().trim()
                : KnowledgeDocBO.SCOPE_PRIVATE;
        knowledgeAccessGuard.assertCanCreateScope(scope);

        // 一个 owner 一个私有库（管理员不受限）。库是权限容器不是分类目录，
        // 分类走文档上的 category 字段，不靠多建库。
        Integer ownerIdForNewBase = KnowledgeDocBO.SCOPE_SHARED.equalsIgnoreCase(scope)
                ? KnowledgeBaseBO.OWNER_PUBLIC : userId;
        knowledgeAccessGuard.assertCanAddBase(ownerIdForNewBase, scope);

        KnowledgeBaseBO bo = new KnowledgeBaseBO();
        bo.setName(req.getName().trim());
        bo.setScope(scope);
        // 公共库的归属人固定 0（无主），私有库挂到当前用户
        bo.setOwnerId(ownerIdForNewBase);
        bo.setDescription(req.getDescription());
        bo.setChunkMethod(req.getChunkMethod());
        bo.setChunkTokenNum(req.getChunkTokenNum());
        bo.setChunkOverlap(req.getChunkOverlap());
        bo.setEnabled(req.getEnabled());
        knowledgeBaseService.insert(bo);

        KnowledgeBaseResp resp = knowledgeConvert.toResp(bo);
        resp.setDocCount(0L);
        return ApiResponse.success(resp);
    }

    /**
     * 改库。只能改自己的库（管理员不限）。
     *
     * <p><b>改不了可见性与归属</b>：请求里的 {@code scope} 字段在这个接口被忽略，
     * 改可见性要走专门的接口（本期不做）。理由见 {@code KnowledgeBaseService.update}。
     */
    @PutMapping("/bases/{id}")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:upload")
    @Operation(summary = "改库", description = "改名字/说明/切法/启用状态；不能改可见性")
    public ApiResponse<KnowledgeBaseResp> updateBase(
            @Parameter(description = "库ID") @PathVariable("id") Long id,
            @RequestBody KnowledgeBaseReq req) {
        Integer userId = knowledgeAccessGuard.currentUserId();
        KnowledgeBaseBO kb = knowledgeBaseService.get(id);
        knowledgeAccessGuard.assertCanManageKb(kb, userId);

        if (org.springframework.util.StringUtils.hasText(req.getName())) {
            kb.setName(req.getName().trim());
        }
        if (req.getDescription() != null) {
            kb.setDescription(req.getDescription());
        }
        if (org.springframework.util.StringUtils.hasText(req.getChunkMethod())) {
            kb.setChunkMethod(req.getChunkMethod().trim());
        }
        if (req.getChunkTokenNum() != null) {
            kb.setChunkTokenNum(req.getChunkTokenNum());
        }
        if (req.getChunkOverlap() != null) {
            kb.setChunkOverlap(req.getChunkOverlap());
        }
        if (req.getEnabled() != null) {
            kb.setEnabled(req.getEnabled());
        }
        knowledgeBaseService.update(kb);
        return ApiResponse.success(toBaseResp(kb));
    }

    /**
     * 删库。<b>非空库拒绝删除</b>，默认库拒绝删除。
     *
     * <p>不做级联：删一个库要同时清向量、原文、文档账本、块账本四处，任一处失败就是脏数据。
     * 强制先清空再删，成本低且可逆。
     */
    @DeleteMapping("/bases/{id}")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:delete")
    @Operation(summary = "删库", description = "空库才能删；默认库不能删")
    public ApiResponse<Void> deleteBase(@Parameter(description = "库ID") @PathVariable("id") Long id) {
        Integer userId = knowledgeAccessGuard.currentUserId();
        KnowledgeBaseBO kb = knowledgeBaseService.get(id);
        knowledgeAccessGuard.assertCanManageKb(kb, userId);
        knowledgeBaseService.delete(id);
        return ApiResponse.success();
    }

    /** 库 BO → Resp，顺带补 docCount。 */
    private KnowledgeBaseResp toBaseResp(KnowledgeBaseBO kb) {
        KnowledgeBaseResp resp = knowledgeConvert.toResp(kb);
        resp.setDocCount(knowledgeBaseService.countDocs(kb.getId()));
        return resp;
    }

    // ==================== 删除 ====================

    /**
     * 删除一份资料：向量库 → 磁盘原文 → 账本，三步幂等。
     *
     * <p>非管理员只能删自己上传的。
     */
    @DeleteMapping("/documents/{id}")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:delete")
    @Operation(summary = "删除文档", description = "同步删除 Qdrant 向量、磁盘原文与账本记录")
    public ApiResponse<Void> deleteDocument(
            @Parameter(description = "文档ID（账本自增主键）") @PathVariable("id") Long id) {
        Integer userId = knowledgeAccessGuard.currentUserId();
        knowledgeIngestAppService.delete(id, userId);
        return ApiResponse.success();
    }

    /**
     * 按 docId 重建索引：读磁盘原文 → 重新切块 → 换向量与分块目录。
     *
     * <p><b>不落盘、不删原文、不新建账本</b>，这是与上传的本质区别。
     * 换 embedding 模型或改切块规则后用它，不要把原文重传一遍——
     * 重传会走进落盘与删旧副本分支，原文是唯一无损源，不能拿去冒险。
     *
     * <p>权限复用 {@code upload}：重建等价于"重新入库一次"，
     * 不该比上传更低，也不必新造一个权限码去改权限表。
     */
    @PostMapping("/documents/{id}/reindex")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:upload")
    @Operation(summary = "重建文档索引",
            description = "按 docId 读原文重新切块，不落盘、不删原文；改切块规则或换模型后使用")
    public ApiResponse<KnowledgeCreateResultResp> reindexDocument(
            @Parameter(description = "文档ID（账本自增主键）") @PathVariable("id") Long id) {
        return ApiResponse.success(toCreateResult(knowledgeIngestAppService.reindex(id)));
    }

    // ==================== 检索调试 ====================

    /**
     * 检索调试接口：直接看 RAG 命中了什么、分数多少。
     *
     * <p>这是排查 RAG 的主要手段：不依赖对话，直接问一句就能看到召回结果。
     *
     * @param q 问题文本
     * @return 命中的块（分数、标题、章节、片段）
     */
    @GetMapping("/search")
    @ResponseBody
    @SaCheckPermission("system:knowledge:api:search")
    @Operation(summary = "检索调试", description = "直接查看 RAG 命中结果与相似度分数")
    public ApiResponse<KnowledgeSearchResp> search(
            @Parameter(description = "问题文本") @RequestParam("q") String q) {
        // 与对话链路用同一套过滤（user_id / scope），否则调试结果会误导
        return ApiResponse.success(toSearchResp(q,
                retrievalService.searchForDebug(q, knowledgeAccessGuard.currentUserId())));
    }

    // ==================== Map → Resp 转换 ====================

    /**
     * 把入库编排返回的 Map 转成明确出参。
     *
     * <p>编排层用 Map 是因为它还要带出"临时算出来的 contentHash"这类非持久化字段；
     * 到了 web 边界就换成 {@link KnowledgeCreateResultResp}，让前端能拿到哪些字段一目了然。
     */
    private static KnowledgeCreateResultResp toCreateResult(Map<String, Object> data) {
        KnowledgeCreateResultResp resp = new KnowledgeCreateResultResp();
        resp.setId(asLong(data.get("id")));
        resp.setContentHash((String) data.get("contentHash"));
        resp.setTitle((String) data.get("title"));
        resp.setCharCount(asInt(data.get("charCount")));
        resp.setChunkCount(asInt(data.get("chunkCount")));
        resp.setScope((String) data.get("scope"));
        resp.setStatus((String) data.get("status"));
        return resp;
    }

    /** Map → 连通性自检出参。 */
    private static KnowledgePingResp toPingResp(Map<String, Object> data) {
        KnowledgePingResp resp = new KnowledgePingResp();
        resp.setEnabled(asBool(data.get("enabled")));
        resp.setQdrantAddress((String) data.get("qdrantAddress"));
        resp.setCollection((String) data.get("collection"));
        resp.setQdrantReachable(asBool(data.get("qdrantReachable")));
        resp.setCollectionExists(asBool(data.get("collectionExists")));
        resp.setPointsCount(asLong(data.get("pointsCount")));
        resp.setVectorSize(asInt(data.get("vectorSize")));
        resp.setNote((String) data.get("note"));
        resp.setEmbeddingConfigured(asBool(data.get("embeddingConfigured")));
        resp.setHint((String) data.get("hint"));
        return resp;
    }

    /** Map → 普通用户版自检出参：只回答「能不能用」，不携带任何诊断信息。 */
    private static KnowledgePingPublicResp toPublicPingResp(Map<String, Object> data) {
        boolean available = Boolean.TRUE.equals(asBool(data.get("enabled")))
            && Boolean.TRUE.equals(asBool(data.get("qdrantReachable")))
            && Boolean.TRUE.equals(asBool(data.get("collectionExists")))
            && Boolean.TRUE.equals(asBool(data.get("embeddingConfigured")));

        KnowledgePingPublicResp resp = new KnowledgePingPublicResp();
        resp.setAvailable(available);
        resp.setMessage(available ? "知识库可用" : "知识库暂不可用，请联系管理员");
        return resp;
    }

    /** Map → 统计出参。 */
    private static KnowledgeStatsResp toStatsResp(Map<String, Object> data) {
        KnowledgeStatsResp resp = new KnowledgeStatsResp();
        resp.setDocCount(asInt(data.get("docCount")));
        resp.setSuccessCount(asInt(data.get("successCount")));
        resp.setFailedCount(asInt(data.get("failedCount")));
        resp.setProcessingCount(asInt(data.get("processingCount")));
        resp.setChunkCount(asInt(data.get("chunkCount")));
        resp.setCharCount(asLong(data.get("charCount")));
        return resp;
    }

    /** 检索结果 → 出参（把实际生效的 topK / 阈值 / rerank 参数一并带出，便于判断"为什么没命中"）。 */
    private KnowledgeSearchResp toSearchResp(String query, List<Map<String, Object>> hits) {
        KnowledgeSearchResp resp = new KnowledgeSearchResp();
        resp.setQuery(query);
        resp.setTopK(retrievalService.getTopK());
        resp.setThreshold(retrievalService.getThreshold());
        resp.setRerankEnabled(retrievalService.isRerankEnabled());
        resp.setRerankModel(retrievalService.getRerankModel());
        resp.setRerankRecallK(retrievalService.getRerankRecallK());
        resp.setRerankRecallThreshold(retrievalService.getRerankRecallThreshold());
        resp.setRerankTopK(retrievalService.getRerankTopK());
        List<KnowledgeSearchResp.Hit> list = new java.util.ArrayList<>(hits == null ? 0 : hits.size());
        if (hits != null) {
            for (Map<String, Object> h : hits) {
                KnowledgeSearchResp.Hit hit = new KnowledgeSearchResp.Hit();
                hit.setScore(h.get("score") instanceof Number n ? n.doubleValue() : null);
                hit.setTitle((String) h.get("title"));
                hit.setHeading((String) h.get("heading"));
                hit.setSource((String) h.get("source"));
                hit.setDocId((String) h.get("docId"));
                hit.setSnippet((String) h.get("snippet"));
                hit.setRerankScore(h.get("rerankScore") instanceof Number n ? n.doubleValue() : null);
                list.add(hit);
            }
        }
        resp.setHits(list);
        return resp;
    }

    private static Boolean asBool(Object value) {
        return value instanceof Boolean b ? b : null;
    }

    private static Long asLong(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }

    private static Integer asInt(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }
}