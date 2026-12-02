package com.xiaozhi.ai.rag;

/**
 * 切块配置：把"切法"从写死的全局常量，变成可以挂在知识库上的参数。
 *
 * <p><b>为什么要有这个类</b>（2026-12-01）：知识库层落地后，库表有 {@code chunkMethod}
 * 字段，但 {@link KnowledgeChunker} 的参数全是 {@code static final}，一个进程只有一套，
 * 库上那个字段只存不读。这个 record 就是"读"的落点。
 *
 * <p><b>AUTO 必须与改造前逐字节等价</b>：{@link #AUTO} 的每个字段取的都是改造前
 * 那些常量的原值，{@code plan(text, title, AUTO)} 直接走老路径，不经过任何新分支。
 * 这条是硬约束——188 块是全部历史评测的锚点。
 *
 * <p><b>OVERLAP 只给新建库用</b>：存量库恒为 AUTO，新切法出问题只影响新库，
 * 回退只需把库的 {@code chunkMethod} 改回 AUTO 再重建。
 *
 * @param method             切法名：AUTO / OVERLAP（其他值一律回退 AUTO，不静默换切法）
 * @param chunkTokens        目标块长（token）；512 是 RAGFlow 出厂默认
 * @param overlapChars       相邻块共享的尾部长度（字符）；AUTO 只在硬切路径生效
 * @param softTarget         true = 块大小是"目标"而非"硬上限"，不可分割的长段允许超
 * @param mergeFirstFragment true = 首块过碎且次块装得下时合并（对应《最终方案》3a）
 * @param tableContextTokens 表格块附带的上文 token 数
 */
public record ChunkConfig(
        String method,
        int chunkTokens,
        int overlapChars,
        boolean softTarget,
        boolean mergeFirstFragment,
        int tableContextTokens) {

    /**
     * 老切法：每个值都等于改造前写死的常量，行为与改造前一致。
     *
     * <p>注意 {@code overlapChars=100} 而不是 0 —— AUTO 在硬切路径上本来就有 100 字重叠，
     * 写成 0 反而会改变行为（虽然当前语料零触发，但代码路径变了就不再是"等价"）。
     */
    public static final ChunkConfig AUTO = new ChunkConfig("AUTO", 512, 100, false, false, 128);

    /**
     * 带块间重叠的切法：软目标 + 正常路径重叠 + 首块合并。
     *
     * <p><b>为什么叫 OVERLAP</b>（2026-12-02 更名，原名 NAIVE）：真正全局生效的差异只有
     * "正常路径重叠"（每块头部补前块尾部 100 字），首块合并只动第 0、1 块，软目标本版未实现。
     * 原名借自 RAGFlow 的 {@code naive.py}，但那边的 naive 是"通用文本顺序切"，
     * 对应的是 {@link #AUTO}，不是这里——叫 NAIVE 属于名实不符。
     *
     * <p>与 AUTO 的差异只有这三项（表格上下文 128、目标 512 与 AUTO 相同）。
     * 分隔符可配这条本版未实现，理由见实施记录：当前语料的分隔符就是句末标点，
     * 可配化没有可观测收益，等真有非中文语料再加。
     *
     * <p>旧值 {@code NAIVE} 仍被 {@link #of} 接受，指向同一个配置（兼容更名前入库的库）。
     */
    public static final ChunkConfig OVERLAP = new ChunkConfig("OVERLAP", 512, 100, true, true, 128);

    /** 按库表 {@code chunkMethod} 取配置；未知值回退 AUTO。 */
    public static ChunkConfig of(String method) {
        if (method == null || method.isBlank()) {
            return AUTO;
        }
        return switch (method.trim().toUpperCase()) {
            case "OVERLAP" -> OVERLAP;
            // 2026-12-02 更名前的旧值：语义完全等价，保留兼容，避免老库读不到配置
            case "NAIVE" -> OVERLAP;
            default -> AUTO;
        };
    }

    /**
     * 是否老切法。
     *
     * <p>方法名不用 {@code isAuto} 之外的吗？这里是 record，不经 MapStruct，用 {@code isAuto} 安全。
     */
    public boolean isAuto() {
        return "AUTO".equalsIgnoreCase(method);
    }
}
