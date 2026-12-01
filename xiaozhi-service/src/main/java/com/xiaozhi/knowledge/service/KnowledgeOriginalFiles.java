package com.xiaozhi.knowledge.service;

import com.xiaozhi.common.config.RagProperties;
import com.xiaozhi.common.config.RuntimePathConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 知识库<b>原文</b>的存储：只管"字节 ↔ 磁盘文件"，不认识上传流程、不认识账本、不认识向量库。
 *
 * <h3>为什么单独一个类（替代原来的 {@code KnowledgePendingFiles}）</h3>
 * 原来那个类把三件事混在一起：暂存目录（两步式上传的中间态）、原文落盘、文件名清洗。
 * 两步式合并之后暂存层没有存在意义了，剩下的只有"把原文存好、删好、找得到"，
 * 所以收成一个职责单一的存储类。
 *
 * <h3>为什么不复用项目的 {@code StorageService}</h3>
 * 那里已经有一套 upload/download/remove 抽象，看起来更省事，但 {@code LocalStorageService}
 * 的根目录是全局 {@code xiaozhi.storage.local.base-dir}（音频、头像等共用），
 * 而知识库原文档目录是独立的 {@code xiaozhi.rag.knowledge.upload-dir}，
 * 且库里 38 条 {@code filePath} 已经按后者写成相对路径。
 * 强行统一会把已入库的原文全部搬走。所以这里单独持有知识库自己的根目录，
 * 将来若要换成 OSS，把这个类的实现替换掉即可（调用方只依赖 save/delete/resolve）。
 *
 * <h3>目录布局</h3>
 * {@code <upload-dir>/<docId>-<安全文件名>}，与历史数据完全一致，因此**已入库的
 * 38 条 filePath 不需要迁移**。文件名规则见 {@link #safeFileName}。
 */
@Slf4j
@Component
public class KnowledgeOriginalFiles {

    /**
     * 单个文件名允许的最大字节数。
     *
     * <p>Linux 上限 255 字节；这里留到 180，因为磁盘上的名字还要加 {@code <docId>-} 前缀，
     * 且 UTF-8 中文一个字 3 字节，余量太小容易踩线。
     */
    private static final int MAX_FILE_NAME_BYTES = 180;

    /** 私人文档子目录名，与 {@code KnowledgeDocBO.SCOPE_PRIVATE} 一致。 */
    public static final String SCOPE_PRIVATE = "private";

    /** 公共语料子目录名。 */
    public static final String SCOPE_SHARED = "shared";

    /**
     * 按库分目录的前缀（2026-12-01 起的主布局）：{@code kb-<库 id>/}。
     *
     * <p>从 {@code private/}、{@code shared/} 两级改成按库分目录的原因：
     * 私有资料不是"一批"，而是"每个人的若干批"，两个抽屉装不下；
     * 而且重建脚本按目录遍历时，能一眼看清每份文件属于哪个库。
     *
     * <p><b>老目录不迁移</b>：{@link #resolve} 会回退查找，存量文件的 filePath 不用改。
     */
    public static final String KB_DIR_PREFIX = "kb-";

    /** 库 id → 子目录名。 */
    public static String kbDir(Long kbId) {
        return KB_DIR_PREFIX + kbId;
    }

    /** 知识库原文档根目录（绝对路径）。 */
    private final Path root;

    public KnowledgeOriginalFiles(RuntimePathConfig runtimePath, RagProperties ragProperties) {
        // 目录解析统一交给 RuntimePathConfig：
        //   留空     → ${xiaozhi.runtime.data-dir}/knowledge（推荐，一处配置管全部落盘文件）
        //   相对路径 → 相对 data-dir
        //   绝对路径 → 原样使用
        //
        // ⚠️ 不要再写死 Windows 盘符：反斜杠在 Linux 上是合法文件名字符，
        //    会把整条路径当成单个目录名创建出来，数据落到谁也找不到的地方。
        String configured = ragProperties.getKnowledge().getUploadDir();
        this.root = (configured == null || configured.isBlank())
                ? runtimePath.resolveStorageKey("knowledge")
                : runtimePath.resolveStorageKey(configured);
        log.info("知识库原文目录: {}（xiaozhi.rag.knowledge.upload-dir={}）",
                root, (configured == null || configured.isBlank()) ? "留空 → data-dir/knowledge" : configured);
    }

    /** 原文档根目录（只读用途：排查、重建索引脚本）。 */
    public Path rootDir() {
        return root;
    }

    /**
     * 把原文写到 {@code <root>/<docId>-<安全文件名>}，返回<b>相对 root 的路径</b>
     * （形如 {@code 3-图书馆借阅规则.md}），直接写进 {@code sys_knowledge_doc.filePath}。
     *
     * <p>用 {@code REPLACE_EXISTING} 的语义：同一 docId 重复入库（<b>内容完全相同</b>的重传，或只改了归类）时覆盖旧文件，
     * 不会在磁盘上留两份。
     *
     * @param docId 账本主键，落盘时必须已经存在
     * @throws IOException 写失败。调用方应视为"该文档没有原文副本"，
     *                     后续无法重建索引 —— 是否让整次入库失败由调用方决定
     */
    public String save(String fileName, byte[] content, Long docId) throws IOException {
        return save(fileName, content, docId, null);
    }

    /**
     * 按<b>库</b>分目录落盘：{@code <root>/kb-<kbId>/<docId>-<名>}（2026-12-01 起的主路径）。
     *
     * <p>与老的按 {@code private/}、{@code shared/} 两级分目录相比，区别只在目录名：
     * 文件名规则、覆盖语义、返回值格式完全一致，所以调用方换一行就行。
     *
     * <p>换库（本期不做）会让新旧路径不同，调用方按 {@code previousPath != storedPath}
     * 删旧副本即可，和以前处理 scope 变更的方式一样。
     *
     * @param kbId 库 id；为空时退化成写 root（兼容老调用方与单测）
     */
    public String saveInKb(String fileName, byte[] content, Long docId, Long kbId) throws IOException {
        if (docId == null) {
            throw new IllegalArgumentException("落盘需要 docId");
        }
        if (kbId == null) {
            return save(fileName, content, docId, (String) null);
        }
        Path dir = root.resolve(kbDir(kbId));
        Files.createDirectories(dir);
        Path target = dir.resolve(docId + "-" + safeFileName(fileName));
        Files.write(target, content,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        return root.relativize(target).toString().replace('\\', '/');
    }

    /**
     * 按可见范围分目录落盘：{@code <root>/private/<docId>-<名>} 或 {@code <root>/shared/<docId>-<名>}。
     *
     * <p><b>为什么要分目录</b>（2026-11-30 M1）：私人文档和公共语料混在同一个目录里，
     * 导致三个后果 —— ①{@code .gitignore} 只能按文件名模式猜，私人件漏网进版本库；
     * ②重建脚本遍历目录会把私人件当公共件重传；③人工备份分不清哪些能外发。
     * 分目录后 {@code .gitignore} 只忽略 {@code private/} 一条即可。
     *
     * <p><b>零迁移</b>：老文件仍留在 root 下，{@link #resolve} 会回退查找，
     * 已入库的 filePath 不需要改；只有新写入和 scope 变更才落到子目录。
     *
     * @param scope {@code private} / {@code shared}；传 null 或空则写 root（兼容老调用方与单测）
     */
    public String save(String fileName, byte[] content, Long docId, String scope) throws IOException {
        if (docId == null) {
            throw new IllegalArgumentException("落盘需要 docId");
        }
        Path dir = scopeDir(scope);        Files.createDirectories(dir);
        Path target = dir.resolve(docId + "-" + safeFileName(fileName));
        Files.write(target, content,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        // 统一用正斜杠：Windows 上 relativize 不含分隔符时本来就是纯文件名，
        // 但一旦路径有多层就会带反斜杠，写进库后再跨平台读会出问题
        return root.relativize(target).toString().replace('\\', '/');
    }

    /** scope → 子目录；未知/空 scope 落 root（保持老行为，不猜可见性）。 */
    private Path scopeDir(String scope) {
        if (SCOPE_PRIVATE.equals(scope)) {
            return root.resolve(SCOPE_PRIVATE);
        }
        if (SCOPE_SHARED.equals(scope)) {
            return root.resolve(SCOPE_SHARED);
        }
        return root;
    }

    /**
     * 删掉一份原文。幂等：文件不存在、路径为空、路径非法都只记一条日志，不抛。
     *
     * <p>为什么不抛：删除文档的主流程是"向量 → 原文 → 账本"，原文删不掉不该阻断
     * 后面删账本（那才是用户看得见的"删不掉了"）。残留文件的危害远小于删不掉的记录。
     */
    public void delete(String storedPath) {
        Path path = resolve(storedPath);
        if (path == null) {
            return;
        }
        try {
            if (Files.deleteIfExists(path)) {
                log.info("已删除知识库原文: {}", storedPath);
            }
        } catch (IOException e) {
            log.warn("删除知识库原文失败（不影响账本删除）: {} ({})", storedPath, e.getMessage());
        }
    }

    /**
     * 把账本里的 {@code filePath} 解析成绝对路径。
     *
     * <p>兼容三种存法：绝对路径（老数据）、相对 root（分目录前的老数据）、相对 root 带 scope 子目录（新数据）。
     * 空/空白返回 {@code null}（表示这篇没有原文副本）。
     *
     * <p><b>回退查找</b>：按字面路径找不到文件时，再去 {@code private/}、{@code shared/} 和 root
     * 各找一次同名文件。这样"文件被搬进子目录但账本没改"和"账本写了子目录但文件还在 root"
     * 两种半迁移状态都能读到，不必先跑一次全量迁移脚本。
     */
    public Path resolve(String storedPath) {
        if (storedPath == null || storedPath.isBlank()) {
            return null;
        }
        Path path = Paths.get(storedPath);
        if (path.isAbsolute()) {
            return path;
        }
        Path direct = root.resolve(path);
        if (Files.exists(direct)) {
            return direct;
        }
        String name = path.getFileName().toString();
        for (Path dir : fallbackDirs()) {
            Path candidate = dir.resolve(name);
            if (Files.exists(candidate)) {
                log.debug("原文按回退路径命中: {} → {}", storedPath, candidate);
                return candidate;
            }
        }
        // 都不存在时返回字面路径：调用方（save/delete）需要它来做"写到哪/删哪"的判断
        return direct;
    }

    /**
     * 回退查找的候选目录，按优先级：{@code private/} → {@code shared/} → root → 各 {@code kb-*}。
     *
     * <p>为什么 kb-* 放最后：存量文件都在前三处，新文件按库分目录。
     * 文件名带 {@code docId} 前缀、全局唯一，所以同一个文件不可能在多个目录下都命中，
     * 顺序只是为了让老数据少走几次 {@code Files.exists}。
     *
     * <p>目录枚举失败（root 还没建、权限不足）只记 debug：回退查找本来就是尽力而为，
     * 找不到时上层会当作"这篇没有原文副本"。
     */
    private List<Path> fallbackDirs() {
        List<Path> dirs = new ArrayList<>();
        dirs.add(root.resolve(SCOPE_PRIVATE));
        dirs.add(root.resolve(SCOPE_SHARED));
        dirs.add(root);
        try (Stream<Path> children = Files.list(root)) {
            children.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith(KB_DIR_PREFIX))
                    .sorted()
                    .forEach(dirs::add);
        } catch (IOException e) {
            log.debug("枚举库目录失败（只影响回退查找）: {}", e.getMessage());
        }
        return dirs;
    }

    /**
     * 文件名清洗：去掉路径分隔符与 Windows 非法字符，并按<b>字节</b>从尾部截断。
     *
     * <p>为什么保留尾部：抓取来的文件名前缀高度重复（如「通知公告-2026-10-26-」），
     * 区分度都在后面；而且扩展名也在尾部，截尾才能保住 {@code .md}。
     */
    static String safeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "unnamed";
        }
        String cleaned = fileName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        return truncateTailToBytes(cleaned, MAX_FILE_NAME_BYTES);
    }

    /** 从尾部按 UTF-8 字节数截断，避免切断多字节字符。 */
    static String truncateTailToBytes(String value, int maxBytes) {
        byte[] all = value.getBytes(StandardCharsets.UTF_8);
        if (all.length <= maxBytes) {
            return value;
        }
        int start = value.length();
        int bytes = 0;
        while (start > 0) {
            int codePoint = value.codePointBefore(start);
            int charCount = Character.charCount(codePoint);
            int byteCount = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + byteCount > maxBytes) {
                break;
            }
            bytes += byteCount;
            start -= charCount;
        }
        // 截断后以 '_' 或 '-' 开头会显得奇怪，去掉前导分隔符
        return value.substring(start).replaceAll("^[_-]+", "");
    }
}