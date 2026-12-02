package com.xiaozhi.ai.rag;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按 RAGFlow 切块机制对齐的切块器（2026-11-29 第二版）。
 *
 * <p><b>与第一版的区别</b>：第一版是"看着 RAGFlow 的思路自己写"，这一版<b>照搬它的算法骨架</b>，
 * 只在三处按本项目语料做偏离（下面逐条标了原因）。
 *
 * <p><b>借的模板与算法</b>（RAGFlow 源码位置）：
 * <ul>
 *   <li>{@code rag/app/one.py} → {@link DocType#ONE} 整篇一块</li>
 *   <li>{@code rag/app/qa.py} → {@link DocType#QA} 一问一答一块</li>
 *   <li>{@code rag/app/laws.py} → {@link DocType#LAW} 按"第X条"聚块</li>
 *   <li>{@code rag/app/book.py} 的 {@code hierarchical_merge} → {@link DocType#GENERAL} 祖先标题链 + 段落聚块</li>
 *   <li>{@code rag/app/naive.py} 的 {@code naive_merge} → 无编号结构时顺序攒块</li>
 *   <li>{@code rag/nlp/__init__.py} 的 {@code BULLET_PATTERN} / {@code bullets_category}
 *       → {@link #bulletsCategory} 五组编号正则投票</li>
 *   <li>{@code make_colon_as_title} → {@link #colonAsTitle} 冒号行提升为标题</li>
 *   <li>Title Chunker 的"超 cap 在句子边界再切" → {@link #hardSplit}</li>
 * </ul>
 *
 * <p><b>三处刻意的偏离</b>：
 * <ol>
 *   <li><b>表格整块原子</b>：RAGFlow 的 Table 模板是"一行一块 + 关键列"，那是给几百行 Excel 用的；
 *       我们的校历/楼层表只有十几行，一行一块会碎成 30 字的渣。改用 General 的"表格上下文窗口"。</li>
 *   <li><b>LAW 不劈条</b>：RAGFlow 的 laws 走 tree_merge，仍会在 token 上限处让步；
 *       我们宁可块数不降，也不让"第四条的（二）"跑到下一块。</li>
 *   <li><b>编号只取前三级</b>：RAGFlow 把"（一）（二）"也当祖先层级，我们的语料里它是正文内容，
 *       当成标题会让每块挂一长串枚举链。章/节/一级序号进链，更深的留正文。</li>
 * </ol>
 *
 * <p><b>与 RAGFlow 一致、第一版做错的地方</b>：标题<b>不是切点</b>。
 * {@code hierarchical_merge} 里标题只用来挂祖先链，切点仍由 token 预算决定；
 * 块内祖先链变化时补写一行进正文，所以 GENERAL 的二次合并<b>允许跨标题</b>（LAW 不允许）。
 *
 * <p><b>纯 JDK</b>：不依赖 Spring / slf4j，可单独 javac 编出来对一目录 md 跑离线体检。
 */
public final class KnowledgeChunker {

    /**
     * 硬切观测回调（2026-12-01 阶段 3）。
     *
     * <p><b>为什么不直接用日志</b>：本类是纯静态工具，{@code .run\tmp} 下的审计脚本会
     * 直接 {@code javac KnowledgeChunker.java} 编译运行，那条链路没有 lombok/slf4j 的 jar。
     * 一旦引入日志依赖，所有审计工具当场编译失败（等于把验证手段砸掉）。
     * 所以这里只留一个回调口，由上层（{@link DocumentIngestService}）注入日志实现；
     * 没人注入时是空操作，行为与加这个字段之前逐位一致。
     *
     * <p>线程安全：只在上层启动时写一次，之后只读，用 volatile 足够。
     */
    private static volatile Consumer<String> hardSplitWatcher = msg -> { };

    /** 注入硬切观测回调；传 null 等于关掉。 */
    public static void setHardSplitWatcher(Consumer<String> watcher) {
        hardSplitWatcher = watcher == null ? msg -> { } : watcher;
    }

    /**
     * 分类贴边观测回调（2026-12-02，方案 P2-1）。
     *
     * <p><b>为什么又是一个回调</b>：与 {@link #hardSplitWatcher} 同一个理由 ——
     * 本类不能依赖日志框架，否则离线审计脚本当场编译失败。
     *
     * <p><b>什么叫贴边</b>：某一类的计数达到阈值的 75%（表格行 ≥6 / 条款 ≥4 / 问号行 ≥6）。
     * 差一点就改判，而改判会换掉整套切法 —— 这就是 P2-1 说的"硬悬崖"。
     * 这里只记录，不干预判定。
     */
    private static volatile Consumer<String> nearBoundaryWatcher = msg -> { };

    /** 注入分类贴边观测回调；传 null 等于关掉。 */
    public static void setNearBoundaryWatcher(Consumer<String> watcher) {
        nearBoundaryWatcher = watcher == null ? msg -> { } : watcher;
    }

    // ---------------------------------------------------------------- 参数（RAGFlow 口径）

    /**
     * 目标块长，<b>单位是 token 不是字</b>。
     *
     * <p>512 = RAGFlow Token Chunker / Title Chunker 的出厂默认（可调 1~2048 / 128~8000）。
     * 中文约 1.5 字/token，512 token ≈ 750 汉字 —— 与第一版 750 字目标等效，
     * 但英文、数字、URL 现在按 4 字符/token 单独计，不再被当汉字高估。
     */
    public static final int CHUNK_TOKEN_NUM = 512;

    /** 整篇不超过这个 token 数就一块（RAGFlow {@code one}）。600 token ≈ 900 汉字。 */
    static final int ONE_MAX_TOKENS = 600;

    /**
     * 二次合并阈值：不足这个 token 数的块并进相邻块。
     *
     * <p>218 是 RAGFlow {@code hierarchical_merge} 里写死的数（≈327 汉字）。
     * 第一版用 120 字（≈80 token），比它保守得多，留下一堆 70~120 字碎块。
     */
    static final int MERGE_FLOOR_TOKENS = 218;

    /**
     * 硬切重叠长度（字符）。相邻两片共享 {@code OVERLAP_CHARS} 个字符的尾巴。
     *
     * <p>语义是<b>重切</b>，不是<b>追加</b>：把下一片的起点往前挪，单片上限不变。
     * 追加会让块变长、触发新的硬切、块数失真，注入时还会"念两遍"。
     *
     * <p>取 100 字而非旧文档 §9.5 的 15~20%（154~205 字）：重切时重叠越长，块数推高越明显，
     * 100 字足够覆盖被劈开的语义单元。旧的 {@code OVERLAP=80} 字在 69 篇上一次没触发，
     * 这次同样预期零触发，价值在以后入库的无标点长文（语音转写、聊天记录）。
     *
     * <p>放这里而不是 {@code RagProperties}：本类是纯静态工具，没有 Spring 注入，
     * 同包的 {@code KnowledgeHitRenderer} / {@code RetrievalService} 直接读这个常量即可，
     * 满足"去重阈值与重叠长度共用一个常量"的要求。
     */
    static final int OVERLAP_CHARS = 100;

    /**
     * 重切时每轮至少前进的字符数，用于防死循环。
     *
     * <p>{@code rest = rest.substring(cut - back)} 若 {@code cut <= back} 就会原地打转。
     * 窗口被长 heading 压到 140 token（约 210 汉字）时，100 字重叠确实可能吃掉大半窗口。
     */
    static final int MIN_ADVANCE_CHARS = 100;

    /**
     * 表格上下文窗口（token）。RAGFlow 默认 0，可调 0~256；我们设 128。
     *
     * <p>把表格前面那段说明（"本学期校历安排如下"）带进表块，
     * 否则命中校历第 8 周时模型不知道是哪一学期。
     */
    static final int TABLE_CONTEXT_TOKENS = 128;

    /** 硬上限相对目标的放宽系数：枚举项/长条允许撑到 4/3 倍再切，避免把列表劈开。 */
    private static final double STRETCH = 4.0 / 3.0;

    /** 单标题字数上限（2026-11-21 按实测语料标定，不动）。 */
    static final int HEADING_MAX = 45;

    /** 整条标题路径上限（= 45 + 17，不动）。 */
    static final int PATH_MAX = 62;

    /** 导航栏识别：正文开头连续 ≥10 行、每行 ≤14 字且不含句末标点，才当菜单剥掉。 */
    static final int NAV_MIN_RUN = 10;

    static final int NAV_MAX_LEN = 14;

    /** 冒号行提升为标题的最小尾长（RAGFlow {@code make_colon_as_title} 用 32）。 */
    static final int COLON_TITLE_MIN_TAIL = 32;

    // ---------------------------------------------------------------- BULLET_PATTERN（照搬五组）

    /**
     * 五组编号正则，对应 RAGFlow {@code rag/nlp/__init__.py} 的 BULLET_PATTERN。
     * 组内顺序即层级：index 越小层级越高。正文不属于任何一级，记为 {@link #BODY_LEVEL}。
     */
    private static final Pattern[][] BULLET_PATTERN = {
            // 组 0：中式法律（编 > 章 > 节 > 条 > （一））
            {
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+编"),
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+章"),
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+节"),
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+条"),
                    Pattern.compile("^[（(][零一二三四五六七八九十百]+[)）]")
            },
            // 组 1：阿拉伯（第1章 > 第1节 > 1. > 1.1 > 1.1.1 > 1.1.1.1）
            {
                    Pattern.compile("^第[0-9]+章"),
                    Pattern.compile("^第[0-9]+节"),
                    Pattern.compile("^[0-9]{1,2}[、．]\\s*\\S"),
                    Pattern.compile("^[0-9]{1,2}\\.(?![0-9])\\s*\\S"),
                    Pattern.compile("^[0-9]{1,2}\\.[0-9]{1,2}(?![0-9.])"),
                    Pattern.compile("^[0-9]{1,2}\\.[0-9]{1,2}\\.[0-9]{1,2}(?![0-9.])")
            },
            // 组 2：混合（第一章 > 第一节 > 一、 > （一） > （1））
            {
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+章"),
                    Pattern.compile("^第[零一二三四五六七八九十百千0-9]+节"),
                    Pattern.compile("^[一二三四五六七八九十]+[、.．]"),
                    Pattern.compile("^[（(][一二三四五六七八九十百]+[)）]"),
                    Pattern.compile("^[（(][0-9]+[)）]")
            },
            // 组 3：英文（PART > Chapter > Section > Article）
            {
                    Pattern.compile("^PART\\s+[IVX0-9]+", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("^Chapter\\s+[IVX0-9]+", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("^Section\\s+[0-9]+", Pattern.CASE_INSENSITIVE),
                    Pattern.compile("^Article\\s+[0-9]+", Pattern.CASE_INSENSITIVE)
            },
            // 组 4：Markdown（# ~ ######）
            {
                    Pattern.compile("^#\\s+\\S"),
                    Pattern.compile("^##\\s+\\S"),
                    Pattern.compile("^###\\s+\\S"),
                    Pattern.compile("^####\\s+\\S"),
                    Pattern.compile("^#####\\s+\\S"),
                    Pattern.compile("^######\\s+\\S")
            }
    };

    /** 正文层级（不属于任何编号级别）。 */
    private static final int BODY_LEVEL = 12;

    /**
     * 祖先槽位：0~5 给 Markdown 六级标题，6~8 给编号组的前三级（章 / 节 / 一、）。
     *
     * <p><b>为什么编号组只取前三级</b>：RAGFlow 把"（一）（二）"也当层级，
     * 但我们的语料里枚举项是<b>正文内容</b>（"（三）教学院审核…"），
     * 当成标题会让每块都挂一长串枚举链。所以只让章/节/一级序号进链，更深的留给正文。
     */
    private static final int ANCESTOR_SLOTS = 9;

    private static final int NUMBERED_BASE = 6;

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");

    private static final Pattern ARTICLE =
            Pattern.compile("^第\\s*[一二三四五六七八九十百千零〇两0-9]+\\s*条");

    private static final Pattern CHAPTER =
            Pattern.compile("^第\\s*[一二三四五六七八九十百千零〇两0-9]+\\s*章");

    private static final Pattern TABLE_ROW = Pattern.compile("^\\|.*\\|$");

    private static final Pattern TABLE_SEP = Pattern.compile("^\\|[\\s:|\\-]+\\|$");

    private static final Pattern ENUM_ITEM =
            Pattern.compile("^[（(][一二三四五六七八九十百]+[）)]|^\\d+\\s*[.、．]");

    private static final String[] META_KEYS = {"- 来源栏目：", "- 发布日期：", "- 原文链接："};

    private static final String SENTENCE_ENDS = "。！？；!?;\n";

    private KnowledgeChunker() {
    }

    // ---------------------------------------------------------------- 对外类型

    public enum DocType {
        TABLE, LAW, QA, ONE, GENERAL;

        /**
         * 解析前端/账本传来的类型名；null、空串、未知值一律返回 null（= 走自动判定）。
         *
         * <p><b>不抛异常</b>：类型只是"帮系统判断"的可选提示，传错了不该让整次上传失败。
         * 用户手里是文件、不是枚举名——容忍脏值是这条链路的默认姿态。
         */
        public static DocType parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            for (DocType t : values()) {
                if (t.name().equalsIgnoreCase(raw.trim())) {
                    return t;
                }
            }
            return null;
        }
    }

    public record Chunk(String text, String heading, DocType docType) {
    }

    public record Plan(DocType docType, String title, String body, List<Chunk> chunks) {
    }

    /** 解析出的片段：文本 + 它在选中编号组里的层级。 */
    private record Section(String text, int level) {
    }

    // ---------------------------------------------------------------- token 计数

    /**
     * token 估算，对齐 RAGFlow 口径（它用 tiktoken 真数）。
     *
     * <p>换算依据：中文约 <b>1.5 字/token</b>、英文约 <b>4 字符/token</b>。
     * 按字符类别分别累加，避免把 URL、日期、英文缩写当汉字高估 ——
     * 语料里有大量 {@code https://…} 与 {@code 2026-10-23}，第一版按字数算会虚高。
     *
     * <p>这是估算：对"控制块长"这个用途，±10% 误差不改变切点落在哪。
     */
    public static int numTokens(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < s.length(); i++) {
            if (isCjk(s.charAt(i))) {
                cjk++;
            } else {
                other++;
            }
        }
        return (int) Math.ceil(cjk / 1.5 + other / 4.0);
    }

    private static boolean isCjk(char c) {
        return (c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFF00 && c <= 0xFFEF);
    }

    // ---------------------------------------------------------------- 入口

    public static Plan plan(String rawText, String fallbackTitle) {
        return plan(rawText, fallbackTitle, (DocType) null);
    }

    /**
     * 带「用户声明类型」的入口（2026-12-02）。
     *
     * <p>{@code forced} 非空时跳过 {@link #classify}——用户只是替系统回答
     * "这份资料是什么形态"，切法本身不变。为空时与老路径逐字节一致，
     * 188 块基线不受影响。
     *
     * <p>为什么不校验"声明的类型与正文像不像"：用户手里有原件、系统只有解析后的文本，
     * 谁更可信不需要论证。选错了改一次类型重切即可，不必在这里拦截。
     */
    public static Plan plan(String rawText, String fallbackTitle, DocType forced) {
        String body = prepare(rawText);
        DocType type = forced != null ? forced : classify(body);
        String title = titleOf(body, fallbackTitle);

        List<Chunk> chunks = switch (type) {
            case TABLE -> splitTable(body, title, type);
            case LAW -> splitLaw(body, title, type);
            case QA -> splitQa(body, title, type);
            case ONE -> splitOne(body, title, type);
            case GENERAL -> splitGeneral(body, title, type);
        };
        chunks = mergeSmall(chunks, type);

        if (chunks.isEmpty() && !body.isBlank()) {
            // 兜底只认预处理后的正文：整篇被剔成空（只剩三行元信息）时应当 0 块，
            // 不能回头拿 rawText 兜出一个带 URL 的脏块
            String content = nonHeadingText(body);
            if (!content.isBlank()) {
                chunks = List.of(new Chunk(withHeading(title, content), title, type));
            }
        }
        return new Plan(type, title, body, chunks);
    }

    public static List<Chunk> split(String rawText, String fallbackTitle) {
        return plan(rawText, fallbackTitle).chunks();
    }

    public static List<Chunk> split(String rawText) {
        return split(rawText, "");
    }

    // ---------------------------------------------------------------- 按库配置切法（2026-12-01）

    /**
     * 带切法配置的入口。
     *
     * <p><b>AUTO 走老路径</b>：{@code config} 为空或 {@code AUTO} 时直接调
     * {@link #plan(String, String)}，一行新逻辑都不经过 —— 保证 188 块不变。
     *
     * @param config 切法配置；null 视为 AUTO
     */
    public static Plan plan(String rawText, String fallbackTitle, ChunkConfig config) {
        return plan(rawText, fallbackTitle, config, (DocType) null);
    }

    /**
     * 完整入口：库级切法（AUTO / OVERLAP）+ 文档级类型提示（可空）。
     *
     * <p>两个维度互不干扰：{@code config} 决定"切完怎么后处理"，
     * {@code forced} 决定"用哪套切法"，全空时退化成老路径。
     */
    public static Plan plan(String rawText, String fallbackTitle, ChunkConfig config, DocType forced) {
        if (config == null || config.isAuto()) {
            return plan(rawText, fallbackTitle, forced);
        }
        return planOverlap(rawText, fallbackTitle, config, forced);
    }

    /** 带切法配置的切块。 */
    public static List<Chunk> split(String rawText, String fallbackTitle, ChunkConfig config) {
        return plan(rawText, fallbackTitle, config).chunks();
    }

    /**
     * OVERLAP 切法（2026-12-02 更名前叫 NAIVE）：先用 AUTO 切出基础块，再做两项后处理。
     *
     * <p>为什么不把 config 渗进每个 {@code splitXxx}：那会让 AUTO 的每条分支都多一个判断，
     * 一旦某个分支写错，存量 188 块就跟着变。独立路径的代价是少复用一点代码，
     * 换来的是"OVERLAP 出问题绝不影响 AUTO"。
     *
     * <p>本版实现的差异（相对 AUTO）：
     * <ol>
     *   <li><b>首块合并</b>：AUTO 的二次合并要求同 heading，LAW 的碎首块因此留在原地；
     *       OVERLAP 允许首块跨标题吸收次块。</li>
     *   <li><b>正常路径重叠</b>：AUTO 的重叠只在超长硬切里生效；OVERLAP 让相邻块
     *       共享前一块的尾部。</li>
     * </ol>
     * 软目标与分隔符可配本版未实现，理由见《RAG切块改造实施记录》阶段 2。
     */
    private static Plan planOverlap(String rawText, String fallbackTitle, ChunkConfig cfg, DocType forced) {
        Plan base = plan(rawText, fallbackTitle, forced);
        List<Chunk> chunks = base.chunks();
        if (cfg.mergeFirstFragment()) {
            chunks = mergeFirstFragment(chunks, base.docType());
        }
        if (cfg.overlapChars() > 0) {
            chunks = applyNormalOverlap(chunks, cfg.overlapChars());
        }
        return new Plan(base.docType(), base.title(), base.body(), chunks);
    }

    /**
     * 首块合并：首块过碎、次块装得下就并成一块。
     *
     * <p>对应《RAG切块与注入最终修改方案》的 3a。AUTO 的 {@link #mergeSmall} 已经做过一遍合并，
     * 但它要求同 heading（LAW/TABLE/ONE），所以"首块 41 token、次块 459 token"这种
     * 明明装得下、只是跨了标题的情况会留下一个碎片首块。OVERLAP 只对第 0、1 块放开这一条。
     *
     * <p>只动首块：中部碎片由 {@code mergeSmall} 处理，尾部碎片没有"下一块"可并。
     */
    static List<Chunk> mergeFirstFragment(List<Chunk> chunks, DocType type) {
        // QA 不合并：一问一答是最小语义单位，并起来会让一个问题带上另一个问题。
        // 这条与 mergeSmall 的判断保持一致（那里也是先排除 QA）。
        if (type == DocType.QA || chunks.size() < 2) {
            return chunks;
        }
        Chunk first = chunks.get(0);
        Chunk second = chunks.get(1);
        if (numTokens(first.text()) >= MERGE_FLOOR_TOKENS) {
            return chunks;
        }
        int hard = (int) (CHUNK_TOKEN_NUM * STRETCH);
        if (numTokens(first.text()) + numTokens(second.text()) + 1 > hard) {
            return chunks;
        }
        List<Chunk> out = new ArrayList<>(chunks.size() - 1);
        out.add(new Chunk(first.text() + "\n" + bodyOf(second), first.heading(), type));
        out.addAll(chunks.subList(2, chunks.size()));
        return out;
    }

    /**
     * 正常路径重叠：相邻块共享前一块的尾部。
     *
     * <p>语义是<b>后一块头部补上前一块的尾巴</b>，不是前一块追加 —— 块只变长一点点，
     * 不会触发新的硬切，也不会让注入时"念两遍"（尾巴属于上一块，模型看到的是完整语义单元）。
     *
     * <p>只对<b>同 heading</b> 的相邻块生效：跨标题补会把上一节的结论带进下一节，
     * 检索命中下一节时会读到不属于它的内容。
     *
     * <p>已经是前一块子串的尾巴跳过（重复入库同一文件时可能已带）。
     */
    static List<Chunk> applyNormalOverlap(List<Chunk> chunks, int overlapChars) {
        if (overlapChars <= 0 || chunks.size() < 2) {
            return chunks;
        }
        List<Chunk> out = new ArrayList<>(chunks.size());
        out.add(chunks.get(0));
        for (int i = 1; i < chunks.size(); i++) {
            Chunk prev = chunks.get(i - 1);
            Chunk cur = chunks.get(i);
            // 不按 heading 分组：原文本身是连续的，上一节的收尾句送到下一节开头，
            // 检索时能让"跨节提问"也咬得住（56 号这类法规体，几乎每块都跨 heading，
            // 按 heading 分组等于重叠白做）。
            String tail = tailOf(prev.text(), overlapChars);
            if (tail.isEmpty() || cur.text().contains(tail)) {
                out.add(cur);
                continue;
            }
            out.add(new Chunk(cur.heading() + "\n" + tail + "\n" + bodyOf(cur), cur.heading(), cur.docType()));
        }
        return out;
    }

    /**
     * 取尾部不超过 {@code n} 字的片段，尽量从句子开头起。
     *
     * <p>从"长度为 n 的窗口"里找第一个句末标点，取它之后的部分 —— 尾巴以半句开头
     * 比以"的/了/是"开头更容易读。找不到标点就整段截。
     */
    static String tailOf(String text, int n) {
        if (text == null || text.isEmpty() || n <= 0) {
            return "";
        }
        int start = Math.max(0, text.length() - n);
        for (int i = start; i < text.length(); i++) {
            if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                String tail = text.substring(i + 1).trim();
                if (!tail.isEmpty() && tail.length() <= n) {
                    return tail;
                }
                break;
            }
        }
        return text.substring(start).trim();
    }

    private static String nonHeadingText(String text) {
        StringBuilder sb = new StringBuilder();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || HEADING.matcher(line).matches()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------- 预处理

    /**
     * 预处理：统一空白 → 剔三行重复元信息 → 剥导航栏 → 冒号行提升为标题。
     *
     * <p>前三步是本项目自己的（RAGFlow 没有导航栏这回事；剔 URL 对应 Dify 的标准预处理）；
     * 最后一步是 RAGFlow book 模板的原文动作。
     */
    public static String prepare(String rawText) {
        String text = normalize(rawText);
        if (text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);

        int separator = -1;
        for (int i = 0; i < Math.min(lines.length, 40); i++) {
            if ("---".equals(lines[i].trim())) {
                separator = i;
                break;
            }
        }

        List<String> kept = new ArrayList<>(lines.length);
        boolean headerOpen = separator < 0;
        int seen = 0;
        for (int i = 0; i < lines.length; i++) {
            if (i == separator) {
                continue;
            }
            String trimmed = lines[i].trim();
            if (!trimmed.isEmpty()) {
                seen++;
            }
            // 有 --- 分隔线就按线内算头部；没有分隔线时，前 10 个非空行内的元信息行同样剔掉
            // （实测语料里有只写了三行元信息、没画分隔线的空壳页）
            boolean headerZone = separator > 0 ? i < separator : (headerOpen || seen <= 10);
            if (headerZone && startsWithMeta(trimmed)) {
                continue;
            }
            if (separator <= 0 && !trimmed.isEmpty()) {
                headerOpen = false;
            }
            kept.add(lines[i]);
        }
        return colonAsTitle(stripNavigation(String.join("\n", kept).trim()));
    }

    private static boolean startsWithMeta(String line) {
        for (String key : META_KEYS) {
            if (line.startsWith(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 冒号行提升（RAGFlow {@code make_colon_as_title}），<b>本项目收紧了四条</b>。
     *
     * <p>RAGFlow 这条规则是给 PDF 抽出来的书籍文本用的；直接搬到我们的语料 + 用户上传的
     * txt 上会误伤三类行（实测样本见方案文档）：
     * <ul>
     *   <li>{@code 周一 8:00-12:00 …} —— 半角冒号是时间，被拆成"## 周一 8" + "00-12:00…"</li>
     *   <li>{@code 答：先在办事大厅挂失…} —— QA 的答句被拆成"## 答" + 正文</li>
     *   <li>制表符表格行 —— 整行被拆散</li>
     * </ul>
     * 所以：<b>只认全角"："</b>、冒号前紧邻数字（时间/比分）不提升、排除问答标签、排除含制表符的行。
     * 编号小标题（"4、借阅期限：…"）仍然提升 —— 第一版收紧过头把它一起挡了，已回退。
     */
    static String colonAsTitle(String text) {
        if (text.isEmpty()) {
            return text;
        }
        List<String> out = new ArrayList<>();
        for (String raw : text.split("\n", -1)) {
            String line = raw.trim();
            int idx = line.indexOf('：');
            String head = idx > 0 ? line.substring(0, idx) : "";
            boolean labelOnly = head.equals("问") || head.equals("答") || head.equals("Q") || head.equals("A");
            // 冒号前紧邻数字 = 时间/比分（8：50、14：30），不是标题
            boolean timeLike = idx > 0 && Character.isDigit(line.charAt(idx - 1));
            if (idx > 0 && idx <= 20 && !labelOnly && !timeLike
                    && line.indexOf('\t') < 0
                    && !line.startsWith("#") && !line.startsWith("|") && !line.startsWith("-")
                    && line.length() - idx - 1 >= COLON_TITLE_MIN_TAIL) {
                out.add("## " + head);
                out.add(line.substring(idx + 1).trim());
                continue;
            }
            out.add(raw);
        }
        return String.join("\n", out);
    }

    static String stripNavigation(String text) {
        if (text.isEmpty()) {
            return text;
        }
        String[] lines = text.split("\n", -1);
        int index = 0;
        while (index < lines.length) {
            String line = lines[index].trim();
            if (line.isEmpty() || HEADING.matcher(line).matches()) {
                index++;
                continue;
            }
            break;
        }
        int run = 0;
        int cursor = index;
        while (cursor < lines.length) {
            String line = lines[cursor].trim();
            if (line.isEmpty()) {
                cursor++;
                continue;
            }
            if (line.startsWith("#") || line.startsWith("|") || isTableRow(line)) {
                // ⚠️ 2026-11-30：制表符表格行必须在这里 break。
                //    值班表/课程表这类「短单元格 + 连续 10 行以上」的表，
                //    每行长度 ≤14 又不以句号结尾，会被整段误判成网页导航菜单删光 ——
                //    实测「部门0\t周一\t周二\t周三」×10 行 → 0 块，整篇内容静默丢失。
                break;
            }
            if (line.length() <= NAV_MAX_LEN && !endsWithSentence(line)) {
                run++;
                cursor++;
                continue;
            }
            break;
        }
        if (run < NAV_MIN_RUN) {
            return text;
        }
        return String.join("\n", Arrays.copyOfRange(lines, cursor, lines.length)).trim();
    }

    private static boolean endsWithSentence(String line) {
        char last = line.charAt(line.length() - 1);
        return "。！？；".indexOf(last) >= 0;
    }

    private static boolean isEnumeration(String line) {
        return ENUM_ITEM.matcher(line).lookingAt();
    }

    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace("\r\n", "\n").replace('\r', '\n').replace('\u00a0', ' ');
        // ⚠️ 只压空格，**保留制表符**：用户从 Excel/网页复制来的表格，制表符是唯一的结构信号，
        //    旧写法 [ \t]+ → " " 会把整张表压成空格对齐的普通段落，表格再也认不出来。
        s = s.replaceAll(" {2,}", " ");
        s = s.replaceAll("\n{3,}", "\n\n");
        return s.trim();
    }

    /** 表格行：Markdown 管道行，或含 ≥2 个制表符的行（用户从 Excel/网页粘贴的形态）。 */
    private static boolean isTableRow(String line) {
        if (TABLE_ROW.matcher(line).matches()) {
            return true;
        }
        int tabs = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == '\t') {
                tabs++;
            }
        }
        return tabs >= 2;
    }

    // ---------------------------------------------------------------- bullets_category

    /**
     * 五组编号正则投票，返回命中最多的组号；一组都没中返回 -1。
     *
     * <p>RAGFlow {@code bullets_category} 的原逻辑：不猜文档是什么，让编号风格自己投票。
     * 制度类投组 0，抓下来的 md 通知投组 4，纯文本通知一组不中 → 退回 naive。
     */
    static int bulletsCategory(List<String> lines) {
        int best = -1;
        int bestHits = 0;
        for (int g = 0; g < BULLET_PATTERN.length; g++) {
            int hits = 0;
            for (String line : lines) {
                if (levelIn(g, line) >= 0) {
                    hits++;
                }
            }
            if (hits > bestHits) {
                bestHits = hits;
                best = g;
            }
        }
        return best;
    }

    /** 某行在第 g 组里属于第几级；不属于返回 -1。从最深层往上匹配，"### x" 不会被判成 "# x"。 */
    private static int levelIn(int group, String line) {
        Pattern[] patterns = BULLET_PATTERN[group];
        for (int i = patterns.length - 1; i >= 0; i--) {
            if (patterns[i].matcher(line).find()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 切片：Markdown 标题按 # 深度占 0~5 槽，编号行按胜出组的前三级占 6~8 槽，其余是正文。
     *
     * <p>两套结构<b>同时生效</b>：我们的语料是"md 文件里装着中文编号"，
     * 只认一套会漏掉另一套（第一版只认 md，所以"一、二、"完全没有上下文）。
     */
    private static List<Section> sections(String text, int group) {
        List<Section> out = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher md = HEADING.matcher(line);
            if (md.matches()) {
                out.add(new Section(line, md.group(1).length() - 1));
                continue;
            }
            int lv = group < 0 ? -1 : levelIn(group, line);
            int level = (lv >= 0 && lv <= 2) ? NUMBERED_BASE + lv : BODY_LEVEL;
            out.add(new Section(line, level));
        }
        return out;
    }

    // ---------------------------------------------------------------- 分类

    /**
     * 路由到五种切法，判定顺序即优先级。
     *
     * <p>RAGFlow 是让用户建库时选模板；我们没有那个交互，所以用规则自动选。
     * 阈值按 69 篇真实语料标定。
     */
    public static DocType classify(String text) {
        if (text == null || text.isBlank()) {
            return DocType.GENERAL;
        }
        int tableRows = 0;
        int tabRows = 0;
        boolean hasTableSeparator = false;
        int articles = 0;
        int questions = 0;

        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (isTableRow(line)) {
                tableRows++;
                if (line.indexOf('\t') >= 0) {
                    tabRows++;
                }
                if (TABLE_SEP.matcher(line).matches()) {
                    hasTableSeparator = true;
                }
            }
            if (ARTICLE.matcher(line).lookingAt()) {
                articles++;
            }
            if (line.endsWith("？") || line.endsWith("?")) {
                questions++;
            }
        }
        DocType type;
        if (tableRows >= TABLE_ROWS_THRESHOLD && (hasTableSeparator || tabRows >= TABLE_ROWS_THRESHOLD)) {
            type = DocType.TABLE;
        } else if (articles >= ARTICLE_ROWS_THRESHOLD) {
            type = DocType.LAW;
        } else if (questions >= QUESTION_ROWS_THRESHOLD) {
            type = DocType.QA;
        } else if (numTokens(text) <= ONE_MAX_TOKENS) {
            type = DocType.ONE;
        } else {
            type = DocType.GENERAL;
        }
        reportNearBoundary(text, tableRows, articles, questions, type);
        return type;
    }

    /** 表格行阈值（{@code classify} 判 TABLE 用，也用于贴边计算）。 */
    static final int TABLE_ROWS_THRESHOLD = 8;
    /** 「第X条」行阈值（判 LAW 用）。 */
    static final int ARTICLE_ROWS_THRESHOLD = 5;
    /** 问号结尾行阈值（判 QA 用）。 */
    static final int QUESTION_ROWS_THRESHOLD = 8;
    /** 贴边下界 = 阈值 × 75%：表格 6 / 条款 4（3.75 向上取整）/ 问号 6。 */
    private static final double NEAR_BOUNDARY_RATIO = 0.75;
    /** 贴边上界 = 阈值 × 150%：超过它说明判据"远远满足"，不叫贴边，报了只是噪音。 */
    private static final double NEAR_BOUNDARY_CEILING = 1.5;

    /**
     * 分类贴边观测（P2-1）：判据计数落在阈值附近的窄带里，才有观测价值。
     *
     * <p>只打观测，<b>不改任何判定</b>。意义在于：一个文档从 LAW 掉进 GENERAL，
     * 切法会整套换掉，而现在这件事是完全静默的 —— 补料后哪天变的没人知道。
     *
     * <p><b>为什么要有上界</b>（2026-12-02）：第一版只判下界，结果"条款=17、阈值=5"
     * 也报贴边——那是远远满足判据，判定毫不含糊，报出来纯属噪音。真正的贴边是
     * "差一点没够着"或"刚够着一两行"，所以取 [75%, 150%) 这个窄带。
     *
     * @param type 最终判定结果，一并打进日志，便于对照
     */
    private static void reportNearBoundary(String text, int tableRows, int articles, int questions, DocType type) {
        boolean nearTable = inNearBand(tableRows, TABLE_ROWS_THRESHOLD);
        boolean nearLaw = inNearBand(articles, ARTICLE_ROWS_THRESHOLD);
        boolean nearQa = inNearBand(questions, QUESTION_ROWS_THRESHOLD);
        if (!nearTable && !nearLaw && !nearQa) {
            return;
        }
        nearBoundaryWatcher.accept(String.format(
                "分类贴边：表格行=%d(阈%d) 条款=%d(阈%d) 问号行=%d(阈%d) → 判为 %s，共 %d 字",
                tableRows, TABLE_ROWS_THRESHOLD,
                articles, ARTICLE_ROWS_THRESHOLD,
                questions, QUESTION_ROWS_THRESHOLD,
                type, text.length()));
    }

    /** 计数是否落在 [75%×阈, 150%×阈) 的窄带里。 */
    private static boolean inNearBand(int count, int threshold) {
        return count >= Math.ceil(threshold * NEAR_BOUNDARY_RATIO)
                && count < Math.ceil(threshold * NEAR_BOUNDARY_CEILING);
    }

    static String titleOf(String text, String fallbackTitle) {
        if (text != null) {
            int checked = 0;
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                Matcher m = HEADING.matcher(line);
                if (m.matches() && m.group(1).length() == 1) {
                    return capHeadingText(m.group(2).trim());
                }
                if (++checked >= 6) {
                    break;
                }
            }
        }
        return fallbackTitle == null ? "" : fallbackTitle;
    }

    // ---------------------------------------------------------------- GENERAL：book / naive

    /**
     * GENERAL：先投票，有编号结构走 book 的层级合并，没有就退回 naive 顺序攒块。
     * 这就是 RAGFlow book.py 的两条分支。
     */
    static List<Chunk> splitGeneral(String text, String title, DocType type) {
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        int group = bulletsCategory(lines);
        if (group < 0) {
            return naiveMerge(sections(text, -1), title, type);
        }
        return hierarchicalMerge(sections(text, group), group, title, type);
    }

    /**
     * book 的 {@code hierarchical_merge}：**以正文段落为单位攒块，标题只作祖先链**。
     *
     * <p>这是 RAGFlow 的核心做法，也是第一版最大的误解来源：第一版"遇到标题就切一刀"，
     * 结果通知里的"一、二、三、"每个都成了切点，碎块遍地。RAGFlow 不这么干 ——
     * 标题只用来给段落挂上下文，切点仍然只由 token 预算决定。
     *
     * <p>链的落法：块首用 heading 前缀带一份（payload / 账本要用），
     * 块内如果链变了，就把新链作为一行写进正文 —— 这样跨标题合并不会丢结构，
     * 与 RAGFlow"链在正文里"的效果一致。
     */
    private static List<Chunk> hierarchicalMerge(List<Section> sections, int group,
                                                 String title, DocType type) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bufTokens = 0;
        String chunkHeading = title;
        String currentChain = "";
        String[] ancestors = new String[ANCESTOR_SLOTS];

        for (Section sec : sections) {
            if (sec.level() < ANCESTOR_SLOTS) {
                // 标题：只更新祖先链，**不切块**
                ancestors[sec.level()] = capHeadingText(stripHash(sec.text()));
                Arrays.fill(ancestors, sec.level() + 1, ancestors.length, null);
                continue;
            }
            String chain = capHeadingPath(joinAncestors(ancestors));
            String line = stripHash(sec.text());
            // 块首的链已经在 heading 前缀里，正文不再重复写；只有块内链变了才补一行
            boolean chainChanged = buffer.length() > 0 && !chain.equals(currentChain);
            String piece = chainChanged && !chain.isEmpty() ? chain + "\n" + line : line;
            int cost = numTokens(piece) + 1;

            if (bufTokens > 0 && bufTokens + cost > CHUNK_TOKEN_NUM) {
                flushGeneral(out, buffer, chunkHeading, type);
                bufTokens = 0;
                currentChain = "";
                piece = line;
                cost = numTokens(piece) + 1;
            }
            if (buffer.length() == 0) {
                chunkHeading = chain.isEmpty() ? title : chain;
            }
            buffer.append(piece).append('\n');
            bufTokens += cost;
            currentChain = chain;
        }
        flushGeneral(out, buffer, chunkHeading, type);
        return out;
    }

    /**
     * 返回本篇被当作"结构标题"的行（Markdown 标题 + 胜出编号组的前三级）。
     *
     * <p>这些行进 heading 祖先链、不进正文，离线零丢失校验要按这个口径还原应有正文。
     */
    public static java.util.Set<String> structureLines(String preparedBody) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (preparedBody == null || preparedBody.isBlank()) {
            return out;
        }
        List<String> lines = new ArrayList<>();
        for (String raw : preparedBody.split("\n")) {
            String line = raw.trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        int group = bulletsCategory(lines);
        for (Section sec : sections(preparedBody, group)) {
            if (sec.level() < ANCESTOR_SLOTS) {
                out.add(sec.text());
            }
        }
        return out;
    }

    private static String joinAncestors(String[] ancestors) {
        List<String> parts = new ArrayList<>();
        for (String a : ancestors) {
            if (a != null && !a.isEmpty()) {
                parts.add(a);
            }
        }
        return String.join(" > ", parts);
    }

    /** naive 的 {@code naive_merge}：无编号结构时顺序攒到 token 上限封块，超限按句末标点再切。 */
    private static List<Chunk> naiveMerge(List<Section> sections, String title, DocType type) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bufTokens = 0;
        for (Section sec : sections) {
            String line = stripHash(sec.text());
            int cost = numTokens(line) + 1;
            if (bufTokens > 0 && bufTokens + cost > CHUNK_TOKEN_NUM) {
                flushGeneral(out, buffer, title, type);
                bufTokens = 0;
            }
            buffer.append(line).append('\n');
            bufTokens += cost;
        }
        flushGeneral(out, buffer, title, type);
        return out;
    }

    private static void flushGeneral(List<Chunk> out, StringBuilder buffer, String heading, DocType type) {
        String body = buffer.toString().trim();
        buffer.setLength(0);
        if (body.isEmpty()) {
            return;
        }
        for (String piece : hardSplit(body, bodyTokenLimit(heading))) {
            out.add(new Chunk(withHeading(heading, piece), heading, type));
        }
    }

    // ---------------------------------------------------------------- LAW

    /**
     * laws：切点只落在"第X条"行首，连续短条攒到目标 token 数。
     *
     * <p><b>偏离 RAGFlow</b>：它的 tree_merge 仍会在 token 上限处把一条切开；我们不让 ——
     * 实测 55 号被平切后"第四条"的（一）在块 0、（二）在块 1，命中哪块都答不全。
     */
    static List<Chunk> splitLaw(String text, String title, DocType type) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bufTokens = 0;
        String chapter = "";
        int hard = (int) (CHUNK_TOKEN_NUM * STRETCH);
        boolean skippedH1 = false;

        for (String raw : text.split("\n")) {
            String line = stripHash(raw);
            if (line.isEmpty()) {
                continue;
            }
            // 文档大标题已在 heading 前缀里，不进正文（否则首块块首是标题而不是"第X条"）
            Matcher h1 = HEADING.matcher(raw.trim());
            if (!skippedH1 && h1.matches() && h1.group(1).length() == 1) {
                skippedH1 = true;
                continue;
            }
            if (CHAPTER.matcher(line).lookingAt() && line.length() <= 40) {
                if (bufTokens < MERGE_FLOOR_TOKENS && !out.isEmpty()) {
                    String body = buffer.toString().trim();
                    String withChapter = chapter.isEmpty() ? body : chapter + "\n" + body;
                    if (!tryAppendToLast(out, withChapter, type)) {
                        flushLaw(out, buffer, title, chapter, type);
                    }
                    buffer.setLength(0);
                    bufTokens = 0;
                } else if (bufTokens > 0) {
                    flushLaw(out, buffer, title, chapter, type);
                    bufTokens = 0;
                }
                chapter = line;
                continue;
            }
            int cost = numTokens(line) + 1;
            if (ARTICLE.matcher(line).lookingAt() && bufTokens >= CHUNK_TOKEN_NUM * 3 / 5) {
                flushLaw(out, buffer, title, chapter, type);
                bufTokens = 0;
            }
            if (bufTokens + cost > hard) {
                flushLaw(out, buffer, title, chapter, type);
                bufTokens = 0;
            }
            buffer.append(line).append('\n');
            bufTokens += cost;
        }
        flushLaw(out, buffer, title, chapter, type);
        return out;
    }

    private static void flushLaw(List<Chunk> out, StringBuilder buffer, String title,
                                 String chapter, DocType type) {
        String body = buffer.toString().trim();
        buffer.setLength(0);
        if (body.isEmpty()) {
            return;
        }
        String heading = chapter.isEmpty() ? title : capHeadingPath(title + " > " + chapter);
        for (String piece : hardSplit(body, bodyTokenLimit(heading))) {
            out.add(new Chunk(withHeading(heading, piece), heading, type));
        }
    }

    // ---------------------------------------------------------------- QA / ONE / TABLE

    /** qa：一问一答一块，答案跟着问题走。 */
    static List<Chunk> splitQa(String text, String title, DocType type) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bufTokens = 0;
        int hard = (int) (CHUNK_TOKEN_NUM * STRETCH);
        boolean skippedH1 = false;
        boolean seenQuestion = false;

        for (String raw : text.split("\n")) {
            String line = stripHash(raw);
            if (line.isEmpty()) {
                continue;
            }
            // 文档大标题只作 heading 前缀，不能自己占一块（否则首块是个只有标题的空块）
            Matcher h1 = HEADING.matcher(raw.trim());
            if (!skippedH1 && h1.matches() && h1.group(1).length() == 1) {
                skippedH1 = true;
                continue;
            }
            boolean question = line.endsWith("？") || line.endsWith("?")
                    || line.startsWith("问：") || line.startsWith("问:");
            // 用户上传的纯文本没有 # 号，首行"校园卡常见问题"这类短标题不是 H1，
            // 不能因为下一行是问句就把它单独切成一块（实测曾产出 18 字的标题空块）。
            // 处理：并进第一问所在的块，字符一行不丢。
            if (question && buffer.length() > 0 && seenQuestion) {
                flushQa(out, buffer, title, type);
                bufTokens = 0;
            }
            if (question) {
                seenQuestion = true;
            }
            int cost = numTokens(line) + 1;
            if (bufTokens + cost > hard) {
                flushQa(out, buffer, title, type);
                bufTokens = 0;
            }
            buffer.append(line).append('\n');
            bufTokens += cost;
        }
        flushQa(out, buffer, title, type);
        return out;
    }

    private static void flushQa(List<Chunk> out, StringBuilder buffer, String title, DocType type) {
        String body = buffer.toString().trim();
        buffer.setLength(0);
        if (body.isEmpty()) {
            return;
        }
        for (String piece : hardSplit(body, bodyTokenLimit(title))) {
            out.add(new Chunk(withHeading(title, piece), title, type));
        }
    }

    /**
     * 表格：整块原子 + 表头随行 + 前文窗口。
     *
     * <p>借 General 的"图表上下文窗口"（{@link #TABLE_CONTEXT_TOKENS}），
     * 不是 Table 模板的"一行一块"—— 我们的表只有十几行，一行一块会碎成 30 字。
     */
    static List<Chunk> splitTable(String text, String title, DocType type) {
        List<List<String>> blocks = new ArrayList<>();
        List<Boolean> tableBlock = new ArrayList<>();
        List<String> current = new ArrayList<>();
        Boolean currentIsTable = null;

        for (String raw : text.split("\n")) {
            String line = stripHash(raw);
            if (line.isEmpty()) {
                continue;
            }
            boolean isTable = isTableRow(line);
            if (currentIsTable != null && isTable != currentIsTable) {
                blocks.add(current);
                tableBlock.add(currentIsTable);
                current = new ArrayList<>();
            }
            currentIsTable = isTable;
            current.add(line);
        }
        if (!current.isEmpty()) {
            blocks.add(current);
            tableBlock.add(currentIsTable);
        }

        List<Chunk> out = new ArrayList<>();
        List<String> pack = new ArrayList<>();
        int tokens = 0;

        for (int b = 0; b < blocks.size(); b++) {
            List<String> unit = blocks.get(b);
            // Markdown 表：首行表头 + 第二行分隔线；制表符表：只有首行表头，没有分隔线
            int headLines = unit.size() > 1 && TABLE_SEP.matcher(unit.get(1)).matches() ? 2
                    : (unit.size() > 1 && unit.get(0).indexOf('\t') >= 0 ? 1 : 0);
            boolean isTable = tableBlock.get(b) && headLines > 0;
            int unitTokens = numTokens(String.join("\n", unit));
            boolean isContext = !isTable && b + 1 < blocks.size() && tableBlock.get(b + 1)
                    && unitTokens <= TABLE_CONTEXT_TOKENS;

            if (!pack.isEmpty() && tokens + unitTokens > CHUNK_TOKEN_NUM && !isContext) {
                out.add(tableChunk(pack, title, type));
                pack = new ArrayList<>();
                tokens = 0;
            }
            if (isTable && unitTokens > (int) (CHUNK_TOKEN_NUM * STRETCH)) {
                out.addAll(splitOversizeTable(unit, headLines, title, type));
                continue;
            }
            pack.addAll(unit);
            tokens += unitTokens;
        }
        if (!pack.isEmpty()) {
            out.add(tableChunk(pack, title, type));
        }
        return out;
    }

    private static List<Chunk> splitOversizeTable(List<String> unit, int headLines,
                                                  String title, DocType type) {
        List<String> head = unit.subList(0, headLines);
        List<Chunk> out = new ArrayList<>();
        List<String> chunk = new ArrayList<>(head);
        int tokens = numTokens(String.join("\n", head));
        int hard = (int) (CHUNK_TOKEN_NUM * STRETCH);
        for (String row : unit.subList(headLines, unit.size())) {
            int cost = numTokens(row) + 1;
            if (tokens + cost > hard && chunk.size() > headLines) {
                out.add(tableChunk(chunk, title, type));
                chunk = new ArrayList<>(head);
                tokens = numTokens(String.join("\n", head));
            }
            chunk.add(row);
            tokens += cost;
        }
        if (chunk.size() > headLines) {
            out.add(tableChunk(chunk, title, type));
        }
        return out;
    }

    private static Chunk tableChunk(List<String> lines, String title, DocType type) {
        return new Chunk(withHeading(title, String.join("\n", lines).trim()), title, type);
    }

    /** one：整篇一块。子标题保留为正文（去 # 号），短文的节名本身就是检索关键词。 */
    static List<Chunk> splitOne(String text, String title, DocType type) {
        StringBuilder body = new StringBuilder();
        boolean firstHeading = true;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                if (m.group(1).length() == 1 && firstHeading) {
                    firstHeading = false;
                    continue;
                }
                line = m.group(2).trim();
            }
            body.append(line).append('\n');
        }
        String content = body.toString().trim();
        if (content.isEmpty()) {
            return List.of();
        }
        return List.of(new Chunk(withHeading(title, content), title, type));
    }

    // ---------------------------------------------------------------- 切分与合并

    /**
     * 超 cap 按句子边界再切（RAGFlow Title Chunker 的行为）。
     *
     * <p>在 {@code [cap*0.55, cap]} 的字符窗口里找最后一个句末标点；找不到才硬切。
     * 旧实现"切完回退 80 字造重叠"在 69 篇语料上一次没触发，真触发还会制造重复块。
     */
    static List<String> hardSplit(String text, int tokenLimit) {
        List<String> out = new ArrayList<>();
        String rest = text;
        int cuts = 0;
        while (numTokens(rest) > tokenLimit) {
            cuts++;
            int cut = sentenceCut(rest, tokenLimit);
            String piece = rest.substring(0, cut).trim();
            if (!piece.isEmpty()) {
                out.add(piece);
            }
            int back = overlapFor(rest, cut);
            rest = rest.substring(cut - back).trim();
        }
        if (!rest.isEmpty()) {
            out.add(rest);
        }
        // 观测点：正常情况下这段一次都不该进（当前语料最长无标点片段 297 字，离阈值很远）。
        // 一旦报警说明来了"超长无句末标点"的坏文档，块会被动断在半句上，需要人看。
        if (cuts > 0) {
            int[] lens = new int[out.size()];
            for (int i = 0; i < out.size(); i++) {
                lens[i] = out.get(i).length();
            }
            hardSplitWatcher.accept(String.format(
                    "硬切 %d 刀：原文 %d 字 → %d 片 %s，上限 %d token",
                    cuts, text.length(), out.size(), Arrays.toString(lens), tokenLimit));
        }
        return out;
    }

    /**
     * 这一刀往回退多少字符，0 表示顺接、不制造重叠。
     *
     * <p>两道守卫都是防"重叠反而制造新问题"：
     * <ol>
     *   <li><b>死循环</b>：回退量不能吃掉整个切点，否则 {@code rest} 不缩短。
     *       用 {@link #MIN_ADVANCE_CHARS} 保证每轮至少前进这么多。</li>
     *   <li><b>尾碎片</b>：切点之后剩下的本来就不足 {@link #MERGE_FLOOR_TOKENS} 时，
     *       回退只会让最后一片更短，而短块正是本方案要消灭的东西，此时直接顺接。</li>
     * </ol>
     */
    static int overlapFor(String rest, int cut) {
        if (cut <= 0 || cut >= rest.length()) {
            return 0;
        }
        if (numTokens(rest.substring(cut)) < MERGE_FLOOR_TOKENS) {
            return 0;
        }
        return Math.min(OVERLAP_CHARS, Math.max(0, cut - MIN_ADVANCE_CHARS));
    }

    static int sentenceCut(String text, int tokenLimit) {
        int upper = Math.min(text.length(), charWindow(text, tokenLimit));
        int floor = (int) (upper * 0.55);
        int best = -1;
        for (int i = 0; i < upper; i++) {
            if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                best = i + 1;
            }
        }
        return best >= floor ? best : upper;
    }

    /** token 预算换算成字符窗口（按实际中英混排逐字符累加）。 */
    /**
     * token 上限换算成字符位置：返回"前 k 个字符的 token 数仍不超过 tokenLimit"的最大 k。
     *
     * <p>2026-12-01 阶段 3 起对外可见（原 private）：注入侧预算从字符改 token 后，
     * {@code RetrievalService} 需要把"还能放多少 token"翻译成"能切多少字"。
     * 与 {@link #numTokens} 用同一套公式，两处口径不会漂。
     */
    public static int charWindow(String text, int tokenLimit) {
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (isCjk(text.charAt(i))) {
                cjk++;
            } else {
                other++;
            }
            if (Math.ceil(cjk / 1.5 + other / 4.0) > tokenLimit) {
                return i;
            }
        }
        return text.length();
    }

    /** 正文可用 token 额度：heading 前缀也占预算。 */
    static int bodyTokenLimit(String heading) {
        int prefix = heading == null || heading.isEmpty() ? 0 : numTokens(heading) + 1;
        return Math.max(140, (int) (CHUNK_TOKEN_NUM * STRETCH) - prefix);
    }

    private static String withHeading(String heading, String body) {
        return heading == null || heading.isEmpty() ? body : heading + "\n" + body;
    }

    private static String stripHash(String raw) {
        String line = raw.trim();
        if (line.isEmpty()) {
            return "";
        }
        Matcher m = HEADING.matcher(line);
        return m.matches() ? m.group(2).trim() : line;
    }

    private static boolean tryAppendToLast(List<Chunk> out, String body, DocType type) {
        if (body == null || body.isBlank() || out.isEmpty()) {
            return true;
        }
        Chunk last = out.get(out.size() - 1);
        if (numTokens(last.text()) + numTokens(body) + 1 > (int) (CHUNK_TOKEN_NUM * STRETCH)) {
            return false;
        }
        out.set(out.size() - 1, new Chunk(last.text() + "\n" + body, last.heading(), type));
        return true;
    }

    /**
     * 二次合并（RAGFlow {@code hierarchical_merge} 的 218 token 规则）。
     *
     * <p>两遍：先往前并，装不下再往后并。<b>同 heading 才并</b> ——
     * 祖先链在 heading 前缀里，跨标题合并会把链丢掉（RAGFlow 链在正文里所以敢跨）。
     * QA 不合并：一问一答是最小语义单位。
     */
    static List<Chunk> mergeSmall(List<Chunk> chunks, DocType type) {
        if (type == DocType.QA || chunks.size() < 2) {
            return chunks;
        }
        // GENERAL 的祖先链已写进正文（RAGFlow 的做法），跨标题合并不丢结构，故放开；
        // LAW / TABLE / ONE 的章名只在 heading 前缀里，仍要求同 heading 才并。
        boolean crossHeading = type == DocType.GENERAL;
        int hard = (int) (CHUNK_TOKEN_NUM * STRETCH);
        List<Chunk> out = new ArrayList<>();
        for (Chunk chunk : chunks) {
            if (!out.isEmpty() && numTokens(chunk.text()) < MERGE_FLOOR_TOKENS) {
                Chunk last = out.get(out.size() - 1);
                if ((crossHeading || last.heading().equals(chunk.heading()))
                        && numTokens(last.text()) + numTokens(chunk.text()) + 1 <= hard) {
                    out.set(out.size() - 1,
                            new Chunk(last.text() + "\n" + bodyOf(chunk), last.heading(), type));
                    continue;
                }
            }
            out.add(chunk);
        }
        List<Chunk> merged = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) {
            Chunk chunk = out.get(i);
            if (numTokens(chunk.text()) < MERGE_FLOOR_TOKENS && i + 1 < out.size()) {
                Chunk next = out.get(i + 1);
                if ((crossHeading || next.heading().equals(chunk.heading()))
                        && numTokens(chunk.text()) + numTokens(next.text()) + 1 <= hard) {
                    merged.add(new Chunk(chunk.text() + "\n" + bodyOf(next), chunk.heading(), type));
                    i++;
                    continue;
                }
            }
            merged.add(chunk);
        }
        return merged;
    }

    private static String bodyOf(Chunk chunk) {
        String text = chunk.text();
        String heading = chunk.heading();
        if (heading != null && !heading.isEmpty() && text.startsWith(heading)) {
            return text.substring(heading.length()).trim();
        }
        return text;
    }

    // ---------------------------------------------------------------- 标题截断

    static String capHeadingText(String title) {
        if (title == null || title.length() <= HEADING_MAX) {
            return title;
        }
        return "…" + title.substring(title.length() - (HEADING_MAX - 1));
    }

    static String capHeadingPath(String joinedPath) {
        if (joinedPath == null || joinedPath.length() <= PATH_MAX) {
            return joinedPath;
        }
        String[] parts = joinedPath.split(" > ");
        for (int drop = 0; drop < parts.length - 1; drop++) {
            String candidate = String.join(" > ", Arrays.copyOfRange(parts, drop + 1, parts.length));
            if (candidate.length() <= PATH_MAX) {
                return candidate;
            }
        }
        return parts[parts.length - 1];
    }
}
