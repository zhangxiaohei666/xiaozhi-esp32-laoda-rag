package com.xiaozhi.ai.rag;

import com.xiaozhi.common.config.RagProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import com.xiaozhi.utils.DateUtils;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文档入库：解析 → 切块 → 向量化 → 写 Qdrant。
 *
 * <p><b>只负责 RAG 那一半</b>：本类不碰 MySQL 账本、不判断权限。
 * 账本与权限在 {@code KnowledgeIngestAppService}（server 模块），本类只拿一个已存在的
 * {@code docId} 就往向量库写。
 *
 * <p>2026-11-01 重构（身份与指纹分离）：
 * <ul>
 *   <li>向量库里的 {@code doc_id} 从「内容哈希字符串」改成「账本自增主键的数字字符串」。
 *       自增 id 永不变，所以改哈希算法时向量库完全不用动。</li>
 *   <li>{@link #computeContentHash} 只依赖内容（{@code sha256(字节数|md5(内容))}），
 *       <b>不含 userId、不含文件名</b> —— 它降级为"去重指纹"，不再是身份。</li>
 *   <li>payload 额外带一个 {@code content_hash}，方便排查"这条向量属于哪份内容"。</li>
 * </ul>
 *
 * <p>⚠️ Qdrant 里 {@code doc_id} 的 payload 索引类型是 {@code keyword}，
 * 所以必须存<b>字符串</b>（{@code String.valueOf(id)}），过滤时也必须传字符串，
 * 否则匹配不上。
 */
@Slf4j
@Component
public class DocumentIngestService {

    /**
     * 当前正在切块的文档名，只给硬切告警拼日志用。
     *
     * <p>用 ThreadLocal 是因为切块器是静态方法、拿不到实例上下文；切完立刻 remove，
     * 防止线程池复用把上一份文档的名字带进下一篇的告警里。
     */
    private static final ThreadLocal<String> CHUNK_LABEL = new ThreadLocal<>();

    /**
     * 把切块器的硬切观测接到本类的日志上（2026-12-01 阶段 3）。
     *
     * <p>切块器不引日志依赖（审计脚本要直接 javac 它），所以由这里注入回调。
     * 正常情况下这条 warn 一次都不该出现；出现即说明有"超长无句末标点"的文档被硬断在半句上。
     */
    @PostConstruct
    void bridgeChunkWarning() {
        KnowledgeChunker.setHardSplitWatcher(msg -> {
            String label = CHUNK_LABEL.get();
            log.warn("【切块告警·硬切】{} —— {}", label == null ? "(未知文档)" : label, msg);
        });
        // 分类贴边（P2-1）：只记录，不改判定。等宽阈值线，一根日志就能看出
        // "这篇差点被判成 LAW/TABLE/QA"，补料后静默换切法的情况从此有痕迹。
        KnowledgeChunker.setNearBoundaryWatcher(msg -> {
            String label = CHUNK_LABEL.get();
            log.info("【切块告警·贴边】{} —— {}", label == null ? "(未知文档)" : label, msg);
        });
    }

    /**
     * 单文档规模闸（2026-11-30 M1）。
     *
     * <p>上传只卡 20MB 字节，不卡字数：20MB 纯文本约 700 万汉字、约 1 万块，
     * 按 {@link #EMBED_BATCH_SIZE} 每批 10 条要调上千次 embedding，一次上传就能打爆额度。
     * 超限直接拒绝并提示拆分，<b>不静默截断</b>（截断会让用户以为整篇都入库了）。
     */
    private static final int MAX_DOC_CHARS = 100_000;

    /** 单文档最大块数，与 {@link #MAX_DOC_CHARS} 任一超出即拒绝。 */
    private static final int MAX_CHUNKS_PER_DOC = 200;

    /** 切块目标长度（<b>旧切法</b>，仅 {@link #splitLegacy} 使用）。 */
    private static final int CHUNK_TARGET = 600;

    /** 单块硬上限（<b>旧切法</b>，仅 {@link #splitLegacy} 使用）。 */
    private static final int CHUNK_HARD_MAX = 800;

    /** 硬切重叠长度（<b>旧切法</b>；新切法对齐 RAGFlow 默认 0）。 */
    private static final int OVERLAP = 80;

    /**
     * 单次 embedding 的最大条数。
     *
     * <p>阿里云 text-embedding-v3 的硬限制是 10 条；超过会在整篇文档入库时返回
     * {@code 400 InvalidParameter: batch size is invalid, it should not be larger than 10}。
     * 切块后超过 10 块的文档必须分批写入。
     */
    private static final int EMBED_BATCH_SIZE = 10;

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");

    /**
     * 单个标题的字数上限（2026-11-21 补，阈值 45 按实测语料标定）。
     *
     * <p>实测 38 篇语料 56 个标题：最长 43 字（"关于南阳理工学院2025年7月1日—2026年6月30日
     * 本科班级学业导师考核结果的公示"），45 = 43 + 2 余量 → 当前语料零截断。
     * 拦的是 50+ 的病态标题（把整段话写成标题）。
     *
     * <p>超过上限时<b>保留末尾</b> —— 中文公文标题的信息重心在后半段
     * （"…的公示"的"公示"才是类别词），前半段常是"关于开展/关于印发"套话。
     * ⚠️ 但"实义词在尾部"不是普适规律（机构名常在开头），截断有语义损失，
     * 所以上限放得比常见标题宽，让规则保持"保险丝"定位而非常态过滤器。
     *
     * <p>约束关系：PATH_MAX_CHARS ≥ 本值 + 17（两层常见短标题 + 分隔符），
     * 否则"长标题挂树里"必然触发路径截断，本上限形同虚设。
     */
    private static final int HEADING_MAX_CHARS = 45;

    /**
     * 整条标题路径（层级栈拼接后）的字数上限（2026-11-21 补）。
     *
     * <p>防"教材章节树"累积超长：每个单标题都短，但 h1>h2>h3>h4 叠起来轻松破 80 字。
     * 超过上限时<b>从最外层开始丢</b> —— 外层往往是"校务公开""通知公告"这类泛目录词，
     * 信息量最低；最内层是最具体的标题，必须保。
     *
     * <p>62 = 45（单标题上限）+ 17（两层常见短标题 4+4 字 + 分隔符）：
     * 保证"实测最长的 43 字标题挂在树里"不触发路径截断。
     *
     * <p>⚠️ 两个限制缺一不可，防的是不同的失效模式：
     * 只做单标题上限 → 深层叠加漏（每个都 ≤45，叠 4 层 180 字）；
     * 只做路径上限 → 单点爆长漏（45 字合规、50 字也合规）。
     * 当前语料实测最坏路径 43 字 → 全库零截断，规则是保险丝不是常态过滤器。
     */
    private static final int PATH_MAX_CHARS = 62;

    /**
     * 详细追踪开关（读代码调试用）。
     *
     * <p>开启方式：环境变量 {@code KNOWLEDGE_DEBUG_TRACE=true}（或 application.yml 里同名配置）。
     * 开启后会额外打印：
     * <ul>
     *   <li>Tika 解析出的原文前 300 字</li>
     *   <li>每一块的序号 / 字数 / 标题路径</li>
     *   <li>第一块的完整 payload（看清到底往向量库里存了什么）</li>
     *   <li>每一批 embedding 的进度</li>
     * </ul>
     *
     * <p>平时保持关闭：38 篇文档就 82 块，全打出来会刷屏。
     */
    private static volatile boolean traceEnabled = false;

    private final QdrantRagService ragService;

    public DocumentIngestService(QdrantRagService ragService, RagProperties properties) {
        this.ragService = ragService;
        traceEnabled = properties.getKnowledge().isDebugTrace();
        log.info("文档入库服务初始化: 切块目标 {} 字（硬上限 {}，硬切重叠 {}），embedding 每批 {} 条，详细追踪={}",
                CHUNK_TARGET, CHUNK_HARD_MAX, OVERLAP, EMBED_BATCH_SIZE, traceEnabled ? "开" : "关");
        if (traceEnabled) {
            log.info("  ⚠️ xiaozhi.rag.knowledge.debug-trace=true：入库时会打印切块明细与 payload，仅用于调试，记得关掉");
        }
    }

    /** 裁剪文本用于日志预览（避免刷屏）。 */
    private static String preview(String text, int max) {
        if (text == null) {
            return "null";
        }
        String oneLine = text.replace("\n", "⏎");
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…（共 " + text.length() + " 字）";
    }

    // ---------------------------------------------------------------- 记录类型

    /**
     * 切块结果（块正文 + 标题路径 + 切法类型）。
     *
     * <p>{@code docType} 由 {@link KnowledgeChunker} 判定（ONE/QA/LAW/TABLE/GENERAL），
     * 写进 Qdrant payload 供检索侧按类型加权或过滤。两参构造保留给旧调用方，类型为空串。
     */
    public record Chunk(String text, String heading, String docType) {
        public Chunk(String text, String heading) {
            this(text, heading, "");
        }
    }

    /** 从 Markdown 头部解析出的元信息（没有对应行就为空串）。 */
    public record HeaderInfo(String category, String publishDate, String url) {
    }

    /**
     * 入库选项。
     *
     * @param docId       账本主键（<b>必填</b>）—— 向量库与分块表都用它关联
     * @param contentHash 内容指纹（可空，仅写进 payload 便于排查）
     * @param storedPath  原文保存位置（<b>相对上传根目录</b>的路径，如 {@code 3-图书馆规则.md}）。
     *                    由编排层负责落盘并把路径传进来 —— RAG 层不碰业务文件存储。
     *                    可空：抓取器/批量导入这类场景不落磁盘。
     * @param sourceUrl   原文链接（可空，会被 md 头部的「原文链接：」兜底）
     * @param userId      归属用户（null 视为 0）
     * @param scope       可见性 private / shared；空则 private
     * @param category    归类；空则用 md 头部「来源栏目：」
     * @param publishDate 发布日期 yyyy-MM-dd；空则用 md 头部「发布日期：」
     * @param kbId        所属知识库 id，写进向量 payload 的 {@code kb_id}，检索时按它过滤。
     *                    为空按默认库 {@code 1} 处理（2026-12-01 加）
     * @param docType     用户声明的资料形态（QA / LAW / TABLE / GENERAL）；null = 自动判定（2026-12-02 加）
     */
    public record IngestOptions(Long docId, String contentHash, String storedPath, String sourceUrl,
                                Integer userId, String scope, String category, String publishDate,
                                Long kbId, String chunkMethod, String docType) {

        /** 抓取器/批量导入的便捷构造：无指纹、不落盘、共享可见、落默认库、老切法、自动判型。 */
        public static IngestOptions of(String sourceUrl, Integer userId) {
            return new IngestOptions(null, null, null, sourceUrl, userId, "shared", null, null, 1L, "AUTO", null);
        }

        /**
         * 兼容构造：不带切法与类型，按 AUTO + 自动判型处理。
         *
         * <p>让"不关心切法"的调用方（抓取器、批量导入）不必逐处补参数；
         * 上传与重建请用完整 11 参构造，否则用户选的资料形态会被丢掉。
         */
        public IngestOptions(Long docId, String contentHash, String storedPath, String sourceUrl,
                             Integer userId, String scope, String category, String publishDate, Long kbId) {
            this(docId, contentHash, storedPath, sourceUrl, userId, scope, category, publishDate, kbId, "AUTO", null);
        }

        /**
         * 兼容构造：不带 kbId / 切法 / 类型的老调用方，自动落默认库 + 老切法 + 自动判型。
         *
         * <p>保留它是为了让 {@code DocumentIngestService} 的签名改动不外溢到每个调用点；
         * 真正需要按库入库的地方请用完整构造，否则资料会被静默塞进默认库。
         */
        public IngestOptions(Long docId, String contentHash, String storedPath, String sourceUrl,
                             Integer userId, String scope, String category, String publishDate) {
            this(docId, contentHash, storedPath, sourceUrl, userId, scope, category, publishDate, 1L, "AUTO", null);
        }

        /**
         * 实际写进 payload 的库号：null 兜底成默认库 {@code 1}（公共库）。
         *
         * <p><b>这个兜底只服务于抓取器 / 批量导入</b>——它们的资料本来就该进公共库。
         * <b>上传与重建不得依赖它</b>：上传走 {@code resolveTargetKb} 保证非空，
         * 重建在 {@code KnowledgeIngestAppService.reindex} 已显式拒绝 kbId 为空的账本
         * （2026-12-03），否则私人分块会被写成公共库分块 —— 直接泄露。
         */
        public long kbIdOrDefault() {
            return kbId == null ? 1L : kbId;
        }

        /** 实际使用的切法：null/空兜底成 AUTO。 */
        public String chunkMethodOrDefault() {
            return chunkMethod == null || chunkMethod.isBlank() ? "AUTO" : chunkMethod;
        }
    }

    /**
     * 入库结果。
     *
     * @param chunks     每块的标题路径与正文（正文只进向量库，账本只记目录）
     * @param storedPath 原文落盘绝对路径；空串表示落盘失败（不影响入库）
     */
    public record IngestResult(Long docId, String contentHash, String title, int charCount,
                               int chunkCount, List<Chunk> chunks, String storedPath, long pointsAfter,
                               String docType) {
    }

    // ---------------------------------------------------------------- 元信息解析

    /**
     * 解析 md 头部元信息；遇到第一行 {@code ---} 就停止（避免误伤正文）。
     *
     * <p>约定格式（抓取脚本生成的文件都带这几行）：
     * <pre>
     * - 来源栏目：通知公告
     * - 发布日期：2026-10-23
     * - 原文链接：https://xxx
     * </pre>
     */
    /**
     * 解析文件头部的元信息。
     *
     * <p><b>public 的原因</b>：编排层（{@code KnowledgeIngestAppService}）要在写账本之前
     * 就知道这三个值 —— 否则抓取脚本不传参数时，Qdrant payload 里有值、MySQL 账本里却是空，
     * 两边不一致。让两处共用同一套解析规则，就不会漂移。
     */
    public static HeaderInfo parseHeader(String text) {
        String category = "";
        String publishDate = "";
        String url = "";
        if (text != null) {
            for (String rawLine : text.split("\n")) {
                String line = rawLine.trim();
                if ("---".equals(line)) {
                    break;
                }
                if (line.startsWith("- 来源栏目：")) {
                    category = line.substring("- 来源栏目：".length()).trim();
                } else if (line.startsWith("- 发布日期：")) {
                    String value = line.substring("- 发布日期：".length()).trim();
                    // 只接受 yyyy-MM-dd，别的写法忽略
                    if (value.length() >= 10 && value.charAt(4) == '-' && value.charAt(7) == '-') {
                        publishDate = value.substring(0, 10);
                    }
                } else if (line.startsWith("- 原文链接：")) {
                    url = line.substring("- 原文链接：".length()).trim();
                }
            }
        }
        return new HeaderInfo(category, publishDate, url);
    }

    /** 取第一个非空白值；都为空则返回 fallback。 */
    private static String blankTo(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return fallback == null ? "" : fallback.trim();
    }

    // ---------------------------------------------------------------- 入库主流程

    /** 兼容旧签名。 */
    public IngestResult ingest(String fileName, byte[] content, String sourceUrl, Integer userId) throws Exception {
        return ingest(fileName, content, IngestOptions.of(sourceUrl, userId));
    }

    public IngestResult ingest(String fileName, byte[] content, IngestOptions options) throws Exception {
        IngestOptions opts = options == null ? IngestOptions.of(null, null) : options;
        Long docId = opts.docId();
        if (docId == null) {
            throw new IllegalStateException("缺少 docId：请先在账本里创建文档记录，再调用本方法入库");
        }

        // ① 解析
        String text = extractText(fileName, content);
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("解析后没有取到任何文本（可能是扫描版 PDF，需要 OCR 才能提取）");
        }
        log.info("① 解析: {} 字节 → {} 字纯文本（Tika，{}）", content.length, text.length(), fileName);
        if (traceEnabled) {
            log.info("   [trace] 原文前 300 字: {}", preview(text, 300));
        }

        // ② 切块（委托 KnowledgeChunker：按库的 chunkMethod 选切法，AUTO 走老路径）
        List<Chunk> chunks;
        CHUNK_LABEL.set(fileName);
        try {
            chunks = split(text, stripExtension(fileName), opts.chunkMethodOrDefault(), opts.docType());
        } finally {
            CHUNK_LABEL.remove();
        }
        if (chunks.isEmpty()) {
            throw new IllegalStateException("切块结果为空");
        }
        // ②' 规模闸：20MB 纯文本可达数百万字、上万块，按每批 10 条要调上千次 embedding。
        //     必须在删旧向量（第 ⑤ 步）之前拒绝，否则被拒的文档反而把线上已有向量清空了。
        if (text.length() > MAX_DOC_CHARS || chunks.size() > MAX_CHUNKS_PER_DOC) {
            throw new IllegalStateException("文档过大：" + text.length() + " 字 / " + chunks.size()
                    + " 块，上限 " + MAX_DOC_CHARS + " 字 / " + MAX_CHUNKS_PER_DOC + " 块，请拆分后重新上传");
        }
        int totalChars = chunks.stream().mapToInt(c -> c.text().length()).sum();
        log.info("② 切块: {} 字 → {} 块（平均 {} 字/块）",
                text.length(), chunks.size(), chunks.isEmpty() ? 0 : totalChars / chunks.size());
        if (traceEnabled) {
            for (int i = 0; i < chunks.size(); i++) {
                Chunk c = chunks.get(i);
                log.info("   [trace] 块{}/{}: {} 字, heading=[{}], 开头: {}",
                        i, chunks.size() - 1, c.text().length(), c.heading(), preview(c.text(), 60));
            }
        }

        // ③ 元信息
        int ownerId = opts.userId() == null ? 0 : opts.userId();
        String contentHash = opts.contentHash() != null ? opts.contentHash() : computeContentHash(content);
        String title = stripExtension(fileName);
        String updatedAt = DateUtils.instant().toString();
        HeaderInfo header = parseHeader(text);
        String scope = blankTo(opts.scope(), "private");
        String category = blankTo(opts.category(), header.category());
        String publishDate = blankTo(opts.publishDate(), header.publishDate());
        String effectiveUrl = blankTo(opts.sourceUrl(), header.url());

        // ④ 原文位置：由编排层落盘并传进来（RAG 层不碰业务文件存储，避免两处都写造成重复文件）
        String storedPath = opts.storedPath() == null ? "" : opts.storedPath();

        // ⑤ 幂等占位：真正的"删旧向量"挪到第 ⑦ 步写入前一刻（见下），
        //    这里只留 docId 文本。原因：解析失败、切块为空、规模闸拒绝都发生在此之前，
        //    提前删会让一次被拒的重传把线上已有的好向量清空。
        String docIdText = String.valueOf(docId);

        // ⑥ 组装 Document（正文 + payload）
        List<Document> documents = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            Map<String, Object> metadata = new LinkedHashMap<>();
            // ⚠️ 必须 String：Qdrant 里 doc_id 是 keyword 索引
            metadata.put("doc_id", docIdText);
            metadata.put("chunk_id", docIdText + "-" + i);
            metadata.put("content_hash", contentHash);
            metadata.put("source", fileName);
            metadata.put("title", title);
            metadata.put("heading", chunk.heading());
            metadata.put("url", effectiveUrl);
            metadata.put("category", category);
            metadata.put("publish_date", publishDate);
            // scope 是冗余展示与老逻辑兜底；2026-12-01 起**检索的可见性由 kb_id 决定**
            metadata.put("scope", scope);
            // 所属知识库。检索时必须按它过滤（用户能看的库集合），
            // 没有这个字段的老点会被迁移脚本补上，补不上的要重建。
            // ⚠️ 必须转 int，不能直接放 long：Spring AI 的 QdrantVectorStore 把 payload 值转 proto 时
            // 只认 Integer/Double/Boolean/String，Long 会掉进"其它一律 String.valueOf"的兜底，
            // 于是 kb_id 在 Qdrant 里变成字符串 "2"，而检索侧 b.in("kb_id", List<Long>) 是数字过滤，
            // 匹配不上 —— 表现为"新上传/重建的文档搜不到"（2026-12-01 实测踩到，71 篇存量因为是
            // 迁移脚本 set_payload 补的数字才没暴露）。user_id、chunk_index 本来就是 int，所以正常。
            metadata.put("kb_id", (int) opts.kbIdOrDefault());
            metadata.put("updated_at", updatedAt);
            metadata.put("user_id", ownerId);
            metadata.put("chunk_index", i);
            metadata.put("file_path", storedPath);
            // 切法类型（ONE/QA/LAW/TABLE/GENERAL）：供检索侧按类型加权、注入侧按类型决定截断策略
            metadata.put("doc_type", chunk.docType());
            documents.add(new Document(UUID.randomUUID().toString(), chunk.text(), metadata));
        }

        // ⑦ 分批写入（阿里云 embedding 单次最多 10 条）
        // 幂等：写入前一刻才清同 docId 的旧向量。放在这里而不是解析后，是为了让
        // "解析失败 / 切块为空 / 超规模闸"这几种拒绝完全不碰线上已有数据。
        // ⚠️ 仍非事务：若 embedding 在第 2 批之后失败，旧向量已删、新向量只写了一半，
        //    此时磁盘原文仍在（编排层失败补偿不再删原文），重传即可恢复。
        try {
            ragService.vectorStore().delete(new FilterExpressionBuilder().eq("doc_id", docIdText).build());
            log.debug("已清理同 docId 的旧向量: {}", docIdText);
        } catch (Exception e) {
            log.debug("清理旧向量跳过（集合可能尚不存在）: {}", brief(e));
        }
        int batchCount = (documents.size() + EMBED_BATCH_SIZE - 1) / EMBED_BATCH_SIZE;
        log.info("③ 向量化: {} 块 → 分 {} 批调 embedding（每批最多 {} 条）", documents.size(), batchCount, EMBED_BATCH_SIZE);
        int batchNo = 0;
        for (int from = 0; from < documents.size(); from += EMBED_BATCH_SIZE) {
            int to = Math.min(documents.size(), from + EMBED_BATCH_SIZE);
            batchNo++;
            if (traceEnabled) {
                log.info("   [trace] 第 {}/{} 批: 写入块 {}~{}", batchNo, batchCount, from, to - 1);
            }
            ragService.vectorStore().add(documents.subList(from, to));
        }

        long points = 0L;
        try {
            Object pingPoints = ragService.ping().get("pointsCount");
            if (pingPoints instanceof Number number) {
                points = number.longValue();
            }
        } catch (Exception ignored) {
            // 统计失败不影响入库结果
        }
        log.info("④ 入库完成: id={}, 文件={}, 原文 {} 字 → {} 块 → Qdrant（当前总点数 {}）",
                docId, fileName, text.length(), chunks.size(), points);
        // 块上带着实际使用的形态（自动判定或用户指定），取第一块即代表全篇
        String usedDocType = chunks.isEmpty() ? null : chunks.get(0).docType();
        return new IngestResult(docId, contentHash, title, text.length(), chunks.size(),
                chunks, storedPath, points, usedDocType);
    }

    /** Tika 抽取纯文本。 */
    private String extractText(String fileName, byte[] content) throws Exception {
        BodyContentHandler handler = new BodyContentHandler(-1);
        Metadata metadata = new Metadata();
        metadata.set("resourceName", fileName == null ? "unknown" : fileName);
        try (ByteArrayInputStream in = new ByteArrayInputStream(content)) {
            new AutoDetectParser().parse(in, handler, metadata, new ParseContext());
        }
        return normalize(handler.toString());
    }

    /**
     * 统一换行符、压缩多余空白。
     *
     * <p>⚠️ <b>只压空格，保留制表符</b>（2026-11-30 M1）：用户从 Excel/网页复制来的表格，
     * 制表符是唯一的结构信号。旧写法 {@code [ \t]+ → " "} 会把整张表压成空格对齐的普通段落，
     * 后面 {@link KnowledgeChunker} 再也认不出它是表格。
     * 实测：值班表样本 40 个制表符经 Tika 抽取后仍是 40 个，旧 normalize 之后变 0 个。
     */
    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace("\r\n", "\n").replace('\r', '\n').replace('\u00a0', ' ');
        s = s.replaceAll(" {2,}", " ");
        s = s.replaceAll("\n{3,}", "\n\n");
        return s.trim();
    }

    // ---------------------------------------------------------------- 切块

    /**
     * 切块：<b>委托 {@link KnowledgeChunker}</b>（2026-11-30 M1 起）。
     *
     * <p>旧实现（标题即切点 + 600 目标 / 800 硬切 / 80 重叠）保留在下方
     * {@link #splitLegacy(String)}，仅供回退对照，<b>主链路不再调用</b>。
     *
     * <p>新契约要点：标题<b>不作切点</b>，只用来挂祖先链；切点由 token 预算决定
     * （512 目标 / 683 硬上限 / 重叠 0）；五种切法按文档形态自动路由。
     */
    static List<Chunk> split(String text) {
        return split(text, "");
    }

    /** 带兜底标题的切块（文件名去扩展名后传入，正文没有 H1 时用它）。老切法。 */
    static List<Chunk> split(String text, String fallbackTitle) {
        return split(text, fallbackTitle, null);
    }

    /**
     * 带切法名的切块（2026-12-01 加）。
     *
     * <p>{@code chunkMethod} 为 null / AUTO 时走 {@link KnowledgeChunker#plan(String, String)} 老路径；
     * OVERLAP 走 {@code plan(text, title, ChunkConfig.OVERLAP)}（旧值 NAIVE 等价）。
     */
    static List<Chunk> split(String text, String fallbackTitle, String chunkMethod) {
        return split(text, fallbackTitle, chunkMethod, null);
    }

    /**
     * 带「用户声明类型」的切块（2026-12-02 加）。
     *
     * <p>{@code docType} 是用户上传时选的资料形态（一问一答 / 分条制度 / 表格为主 / 普通文章），
     * 为空表示交给自动判定。它只影响"用哪套切法"，不影响库级后处理（AUTO / OVERLAP），
     * 两个参数各走各的维度。
     */
    static List<Chunk> split(String text, String fallbackTitle, String chunkMethod, String docType) {
        ChunkConfig config = ChunkConfig.of(chunkMethod);
        KnowledgeChunker.DocType forced = KnowledgeChunker.DocType.parse(docType);
        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(text, fallbackTitle, config, forced);
        List<Chunk> out = new ArrayList<>(plan.chunks().size());
        for (KnowledgeChunker.Chunk c : plan.chunks()) {
            out.add(new Chunk(c.text(), c.heading(), c.docType().name()));
        }
        if (traceEnabled) {
            log.info("   [trace] 切块器判定类型={}（{}），切法={}，标题={}，共 {} 块",
                    plan.docType(), forced != null ? "用户指定" : "自动",
                    config.method(), plan.title(), out.size());
        }
        return out;
    }

    /**
     * 旧切法（标题优先、600 兜底、800 硬切、80 重叠）。
     *
     * @deprecated 2026-11-30 起主链路改用 {@link KnowledgeChunker}；保留一版供回退对照，
     *             M1 线上验收通过后删除。
     */
    @Deprecated
    static List<Chunk> splitLegacy(String text) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        List<String> headingStack = new ArrayList<>();
        String currentHeading = "";
        int lineNo = 0;

        for (String rawLine : text.split("\n")) {
            lineNo++;
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher matcher = HEADING.matcher(line);
            if (matcher.matches()) {
                // 标题前先收一刀，保证上一段归属正确的标题
                int before = out.size();
                flush(out, buffer, currentHeading);
                if (traceEnabled && out.size() > before) {
                    log.info("   [trace] 行{}: 遇到标题「{}」→ 先切一刀（生成 {} 块）",
                            lineNo, matcher.group(2).trim(), out.size() - before);
                }
                int level = matcher.group(1).length();
                while (headingStack.size() >= level) {
                    headingStack.remove(headingStack.size() - 1);
                }
                headingStack.add(capHeadingText(matcher.group(2).trim()));
                currentHeading = capHeadingPath(String.join(" > ", headingStack));
                if (traceEnabled) {
                    log.info("   [trace] 行{}: 章节路径更新为「{}」", lineNo, currentHeading);
                }
                // 标题文字本身不进正文，只作为 heading 前缀拼到每一块前面
                continue;
            }
            int bufLen = buffer.length();
            if (bufLen > 0 && bufLen + line.length() + 1 > CHUNK_TARGET) {
                if (traceEnabled) {
                    log.info("   [trace] 行{}: 缓冲区 {} 字 + 本行 {} 字 + 换行 = {} > {} → 切块",
                            lineNo, bufLen, line.length(), bufLen + line.length() + 1, CHUNK_TARGET);
                }
                flush(out, buffer, currentHeading);
            }
            buffer.append(line).append('\n');
        }
        if (traceEnabled && buffer.length() > 0) {
            log.info("   [trace] 文末: 缓冲区还剩 {} 字 → 最后切一刀", buffer.length());
        }
        flush(out, buffer, currentHeading);
        return out;
    }

    /**
     * 单标题截断（{@link #HEADING_MAX_CHARS}）：超过上限保留末尾，加 "…" 标记。
     *
     * <p>中文公文标题的信息重心在后半段（"关于…考核结果的公示"的"公示"才是类别词），
     * 前半段常是"关于开展/关于印发"套话，所以截头不截尾。
     * 标记占 1 字（预留：截 29 字 + "…" = 30），截后总长仍 ≤ 上限。
     */
    private static String capHeadingText(String title) {
        if (title == null || title.length() <= HEADING_MAX_CHARS) {
            return title;
        }
        String kept = title.substring(title.length() - (HEADING_MAX_CHARS - 1));
        log.info("   [trace] 标题 {} 字超上限 {} → 保留末尾: {}",
                title.length(), HEADING_MAX_CHARS, "…" + kept);
        return "…" + kept;
    }

    /**
     * 整条标题路径截断（{@link #PATH_MAX_CHARS}）：超上限时从最外层开始丢。
     *
     * <p>外层是"校务公开""通知公告"这类泛目录词，信息量最低；最内层是最具体的标题，必须保。
     * 按 " > " 分段逐层丢弃，直到长度合规；若最内层自身超 {@link #HEADING_MAX_CHARS}，
     * 会再经 {@link #capHeadingText} 截断（它自带 "…" 标记，标记紧贴被截的位置）。
     * 全部丢完仍超的极端情况只留最内层。
     */
    private static String capHeadingPath(String joinedPath) {
        if (joinedPath == null || joinedPath.length() <= PATH_MAX_CHARS) {
            return joinedPath;
        }
        String[] parts = joinedPath.split(" > ");
        for (int drop = 0; drop < parts.length - 1; drop++) {
            String candidate = String.join(" > ",
                    java.util.Arrays.copyOfRange(parts, drop + 1, parts.length));
            if (candidate.length() <= PATH_MAX_CHARS) {
                log.info("   [trace] 标题路径 {} 字超上限 {} → 丢最外层 {} 层: {}",
                        joinedPath.length(), PATH_MAX_CHARS, drop + 1, candidate);
                // 最内层若自身超 30（在栈更新时已截过一次并带 "…"），这里原样保留标记
                return candidate;
            }
        }
        String last = parts[parts.length - 1];
        log.info("   [trace] 标题路径超上限且丢层无效 → 只留最内层: {}", last);
        return last;
    }

    /**
     * 把缓冲区内容落成块；对超长段落按 {@link #CHUNK_HARD_MAX} 硬切并保留 {@link #OVERLAP} 重叠。
     *
     * <p>普通块（≤800 字）只会循环一次，所以没有重叠；
     * 只有单段超过 800 字、无法按行安全切开时才硬切，那时才需要重叠来补救被切断的句子。
     */
    private static void flush(List<Chunk> out, StringBuilder buffer, String heading) {
        String body = buffer.toString().trim();
        buffer.setLength(0);
        if (body.isEmpty()) {
            return;
        }
        if (traceEnabled) {
            log.info("   [trace]   └─ 落块: 正文 {} 字（加 heading 前缀后 {}, 循环次数 {}）",
                    body.length(), heading.isEmpty() ? body.length() : body.length() + heading.length() + 1,
                    (body.length() + CHUNK_HARD_MAX - 1) / CHUNK_HARD_MAX);
        }
        for (int start = 0; start < body.length(); ) {
            int end = Math.min(body.length(), start + CHUNK_HARD_MAX);
            String piece = body.substring(start, end).trim();
            if (!piece.isEmpty()) {
                String withHeading = heading.isEmpty() ? piece : heading + "\n" + piece;
                out.add(new Chunk(withHeading, heading));
            }
            if (end >= body.length()) {
                break;
            }
            start = Math.max(start + 1, end - OVERLAP);
            if (traceEnabled) {
                log.info("   [trace]   └─ 超长段落硬切: 下一片从 {} 开始（回退 {} 字重叠）", start, OVERLAP);
            }
        }
    }

    // ---------------------------------------------------------------- 指纹与工具

    /**
     * 内容指纹 = {@code sha256(字节数 | md5(内容))}，返回完整 64 位十六进制。
     *
     * <p><b>不含 userId、不含文件名</b>：
     * <ul>
     *   <li>不含 userId → 它才是"内容"的指纹；用户维度交给 {@code uk_owner_hash(userId, contentHash)}</li>
     *   <li>不含文件名 → 同一份内容改个名字不算新文档（符合"指纹"语义）</li>
     *   <li>带字节数 → 防 md5 碰撞（虽然概率极低，但让指纹更稳）</li>
     * </ul>
     *
     * <p>算法要变时：加字段或换实现，并把 {@code sys_knowledge_doc.hashVersion} 自增，
     * 存量数据可以分批重算 —— <b>主键与向量库关联完全不受影响</b>。
     */
    public static String computeContentHash(byte[] content) {
        byte[] safe = content == null ? new byte[0] : content;
        String head = safe.length + "|" + md5Hex(safe);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(head.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("计算内容指纹失败: " + e.getMessage(), e);
        }
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) {
            return "未命名";
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /**
     * 内层 MD5：只用来先把长内容压成短串，不做安全用途。
     *
     * <p><b>⚠️ 禁止在这里加任何"降级返回值"</b>
     *
     * <p>这段代码原本在 catch 里写的是 {@code return String.valueOf(content.length)}，
     * 也就是"MD5 拿不到就把字节数当哈希"。后果不是报错，而是<b>静默丢数据</b>：
     * <pre>
     * head = "5120" + "|" + "5120" = "5120|5120"
     * → contentHash 只取决于文件大小
     * → 两份字节数相同、内容完全不同的文档算出同一个 contentHash
     * → findByOwnerAndHash 判定"这篇已经存在"，走"复用已有记录"分支
     * → resetToProcessing + 重新 ingest，把原来那篇的内容覆盖掉
     * </pre>
     * 用户看到的是"上传成功"，实际上一份文档被另一份顶掉了。
     *
     * <p>MD5 是 JCA 规范要求每个 JRE 都必须提供的算法
     * （{@code MessageDigest} 文档明确列出 MD5 / SHA-1 / SHA-256 为必备），
     * 拿不到说明运行环境本身已经坏了。这种情况必须立刻失败，不能带着错误指纹继续跑。
     */
    private static String md5Hex(byte[] content) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md5.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("计算内容指纹失败：运行环境不支持 MD5", e);
        }
    }

    /** 日志里只打印异常消息的前 120 字。 */
    private static String brief(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 120 ? message.substring(0, 120) + "..." : message;
    }
}