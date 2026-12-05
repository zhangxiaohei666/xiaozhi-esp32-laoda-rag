package com.xiaozhi.ai.llm.memory;

/**
 * 运行时上下文，每次构建 Prompt 时传入。
 * 与 Conversation 的身份属性（ownerId/roleId/sessionId）不同，
 * 这些字段在会话期间可能变化（设备搬迁等）。
 *
 * <p>会话期内<b>稳定</b>的字段放在此处注入 System Prompt（如 location）；
 * 而是由 {@link UserMessageAssembler} 拼接到各条 UserMessage 的文本前缀，
 * 避免 System Prompt 每轮变动导致前缀 KV cache 失效。
 *
 * @param location        设备位置 / Web 端 IP 定位 / null
 * @param ragPipelineMode RAG 管道模式（2026-12-05 新增）：
 *                        <ul>
 *                          <li>{@code true} —— 本轮资料由代码提前检索并注入，禁发"必须先调检索工具"的指令
 *                              （{@code RagTriggerRule.HINT_PIPELINE}）。</li>
 *                          <li>{@code false} —— Agentic 老路径，允许下发强制检索指令
 *                              （{@code RagTriggerRule.HINT}）。</li>
 *                        </ul>
 *                        开关来自 {@code xiaozhi.rag.force-retrieval.enabled}，由调用方每轮传入，
 *                        <b>不落静态状态</b>（否则多用户并发会互相污染）。
 */
public record ConversationContext(
    String location,
    boolean ragPipelineMode
) {
    /** 默认上下文：无位置、Agentic 模式（安全默认 —— 未显式表态一律走老路径） */
    public static final ConversationContext EMPTY = new ConversationContext(null, false);

    /**
     * 兼容旧调用的两参构造。
     *
     * <p>语音链路（{@code Persona}）与既有单测仍用这个签名，它们默认走 Agentic。
     */
    public ConversationContext(String location) {
        this(location, false);
    }
}
