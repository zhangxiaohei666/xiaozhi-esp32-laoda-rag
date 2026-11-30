package com.xiaozhi.ai.rag;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库深度检索工具 {@code knowledge_search_deep}（T2）：常规检索（T1 {@link KnowledgeSearchFunction}）
 * 落空或低分时的<b>唯一补充查询</b>。
 *
 * <p><b>与 T1 的差别</b>（参数全在 {@code xiaozhi.rag.deep.*}）：
 * <ul>
 *   <li>门槛 0.50 → <b>0.35</b>：不走拒答门，否则"常规检索没找到"的问题在 deep 里同样过不了门，工具等于废设</li>
 *   <li>召回 10 → <b>20</b>，且<b>必过重排</b>（{@link RagRerankService#rerankRequired}，不受全局开关约束）</li>
 *   <li>每轮 1 次，与护栏的检索类配额一致（护栏先跑，四条件门后跑，两套独立）</li>
 * </ul>
 *
 * <p><b>四条件硬门（顺序不可换）</b>：
 * <ol>
 *   <li>本轮已执行过 deep → 拒绝（"本轮已执行过深度检索…"）</li>
 *   <li>本轮没执行过 T1 → 拒绝（"请先调用 knowledge_search…"）</li>
 *   <li>T1 首行最高分 ≥0.60 → 拒绝（"常规检索已命中…"）</li>
 *   <li>其余（T1 空、T1 低分、T1 异常降级）→ 执行</li>
 * </ol>
 *
 * <p><b>状态从哪来</b>：只从本轮 {@code ToolResponseMessage} 里读（{@link ToolContext#TOOL_CALL_HISTORY}），
 * <b>不读</b> {@code ToolCallGuard} 的计数器 —— 护栏管"调了几次"（成本），这里管"前提成立不成立"（语义）。
 * 因此本工具<b>不需要轮次键</b>：网页链路缺 ownerId 时护栏放行、四条件门照常按报文判定，
 * <b>绝不能写成 fail-closed</b>，否则网页端永远用不了深度检索。
 *
 * <p>被拒是正常决策路径：只 {@code log.info}，不抛异常、不写审计、不做检索。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "xiaozhi.rag.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(name = "xiaozhi.rag.deep.enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeSearchDeepFunction implements ToolsGlobalRegistry.GlobalFunction {

    public static final String TOOL_NAME = "knowledge_search_deep";

    /** 常规检索"已命中"的判据线：与 T1 描述里的 0.60 是同一个数字（描述与代码同一个真相） */
    static final double HIGH_SCORE = 0.60;

    /** 从 T1 返回的首行里取最高相似度：{@code 知识库命中 5 条（最高相似度 0.81）：} */
    private static final Pattern MAX_SCORE = Pattern.compile("最高相似度\\s*([0-9]+\\.[0-9]+)");

    /** T1/T2 执行成功的返回都以这三句之一开头（被护栏或条件门拒绝的文案不在此列） */
    private static final String[] EXECUTED_PREFIXES = {"知识库命中", "知识库里没有找到", "知识库检索暂时不可用"};

    private static final String TOOL_DESCRIPTION =
            "知识库深度检索：把相似度门槛放宽到 0.35、候选从 5 条扩到 20 条，再用重排模型挑出最相关的几条。"
            + "用于常规检索没查到时的补充查询。"
            + "何时调用：只有 knowledge_search 已经调用过、且它返回'没有找到'或最高相似度<0.60 时才调用。"
            + "不要作为第一个检索工具；每个问题最多调用一次；调用后无论结果如何都不再调用任何检索工具。"
            + "查询词：换一个更具体、更贴近资料原文的说法（同义词、全称、具体部门名），"
            + "不要原样重复上一次的查询词。"
            + "读结果：先看片段有没有真的回答用户的问题，首行分数只作参考。能答就照它答并说明出处；"
            + "答不到就直说知识库里没有这条，可以给方向性建议，"
            + "但不许编造具体的时间、数字、金额、地点、人名，也不要再说'我再查一下'。"
            + "边界：实时座位数据不归本工具，用 library_seat_overview。";

    private final RetrievalService retrievalService;

    /** 护栏：被自己的条件门拒掉时要退掉刚记下的计数，否则改正后重试会被护栏拦死 */
    private final com.xiaozhi.ai.tool.ToolCallGuard toolCallGuard;

    public KnowledgeSearchDeepFunction(RetrievalService retrievalService,
                                       com.xiaozhi.ai.tool.ToolCallGuard toolCallGuard) {
        this.retrievalService = retrievalService;
        this.toolCallGuard = toolCallGuard;
    }

    @Override
    public ToolCallback getFunctionCallTool(ToolSession toolSession) {
        // 注册期绑定会话身份：userId 从 ToolSession 取（绝不接受模型/前端参数传入）。
        Integer userId = toolSession.getUserId();
        return FunctionToolCallback
                .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) ->
                        execute(params.get("query"), userId, toolContext))
                .description(TOOL_DESCRIPTION)
                .inputSchema("""
                        {
                            "type": "object",
                            "properties": {
                                "query": {
                                    "type": "string",
                                    "description": "比上一次更具体、更贴近资料原文的检索词"
                                }
                            },
                            "required": ["query"]
                        }
                        """)
                .inputType(Map.class)
                .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
                .build();
    }

    /**
     * 实际执行体：四条件门 → 深度检索 → 渲染。异常全部吞掉（红线：不许打断对话）。
     */
    String execute(String query, Integer userId, ToolContext toolContext) {
        try {
            if (query == null || query.isBlank()) {
                return "查询词为空，请给出明确的检索问题。";
            }
            TurnState state = readTurnState(toolContext);
            String reject = rejectReason(state);
            if (reject != null) {
                // 护栏在进入工具前已经记了一次；被语义门拒掉的调用不算数，退掉，
                // 否则模型按拒绝文案改正后重试会被护栏以"本轮已调用 1 次"拦死（2026-11-28 实测）。
                toolCallGuard.refund(toolContext == null ? Map.of() : toolContext.getContext(), TOOL_NAME);
                log.info("knowledge_search_deep 被条件门拒绝: query='{}', normalCalls={}, deepCalls={}, normalMaxScore={}",
                        KnowledgeHitRenderer.brief(query), state.normalCalls(), state.deepCalls(), state.normalMaxScore());
                return reject;
            }
            long start = System.nanoTime();
            List<Document> documents = retrievalService.searchDeep(query, userId);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            log.info("knowledge_search_deep 执行: query='{}', userId={}, 命中 {} 条, 耗时 {} ms",
                    KnowledgeHitRenderer.brief(query), userId, documents.size(), elapsedMs);

            if (documents.isEmpty()) {
                return "知识库里没有找到与「" + KnowledgeHitRenderer.brief(query) + "」相关的资料。"
                        + "这就是最终结论：告诉用户知识库里没有这条，可以给方向性建议，"
                        + "但不许凭记忆编造具体的时间、数字、金额、地点、人名，也不要再检索。";
            }
            return KnowledgeHitRenderer.renderHits(documents);
        } catch (Exception e) {
            log.warn("knowledge_search_deep 执行失败，本轮按未查到处理: {}", e.getMessage());
            return "知识库深度检索暂时不可用。告诉用户资料暂时查不到，稍后再试；"
                    + "不要凭记忆编造具体的时间、数字、金额、地点、人名。";
        }
    }

    /**
     * 四条件门的判定：放行返回 {@code null}，拒绝返回固定文案。
     * 顺序不可换：先判"已用过"，再判"前提"，最后判"已有高分命中"。
     */
    String rejectReason(TurnState state) {
        if (state.deepCalls() >= 1) {
            return "本轮已执行过深度检索，不再重复。用已有结果回答；"
                    + "结果答不到就如实说知识库里没有这条，不要编造具体事实。";
        }
        if (state.normalCalls() == 0) {
            return "请先调用 knowledge_search 做常规检索；只有它没找到、或最高相似度<0.60 时才用本工具。";
        }
        if (state.normalMaxScore() != null && state.normalMaxScore() >= HIGH_SCORE) {
            return "常规检索已命中（最高相似度 " + String.format("%.2f", state.normalMaxScore())
                    + "），无需深度检索。按已命中的片段回答；若片段确实答不到用户的问题，"
                    + "就如实说知识库里没有这条，不要编造具体事实。";
        }
        return null;
    }

    /**
     * 从本轮报文读语义状态：从最后一条消息往前扫，遇到第一条 {@link UserMessage} 就停（只看本轮）。
     *
     * <p>只统计<b>真执行过</b>的返回（{@link #EXECUTED_PREFIXES}），护栏/条件门的拒绝文案不算 ——
     * 否则第二次被护栏拦下的调用会被误当成"已经检索过"。
     */
    static TurnState readTurnState(ToolContext toolContext) {
        int normalCalls = 0;
        int deepCalls = 0;
        Double normalMaxScore = null;
        if (toolContext == null) {
            return new TurnState(0, 0, null);
        }
        Object raw = toolContext.getContext().get(ToolContext.TOOL_CALL_HISTORY);
        if (!(raw instanceof List<?> history)) {
            return new TurnState(0, 0, null);
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            if (!(history.get(i) instanceof Message message)) {
                continue;
            }
            if (message instanceof UserMessage) {
                break;
            }
            if (!(message instanceof ToolResponseMessage response)) {
                continue;
            }
            for (ToolResponseMessage.ToolResponse item : response.getResponses()) {
                String data = item.responseData() == null ? "" : item.responseData().stripLeading();
                if (!isExecuted(data)) {
                    continue;
                }
                if (TOOL_NAME.equals(item.name())) {
                    deepCalls++;
                } else if (KnowledgeSearchFunction.TOOL_NAME.equals(item.name())) {
                    normalCalls++;
                    Matcher matcher = MAX_SCORE.matcher(data);
                    if (matcher.find()) {
                        normalMaxScore = Double.parseDouble(matcher.group(1));
                    }
                }
            }
        }
        return new TurnState(normalCalls, deepCalls, normalMaxScore);
    }

    private static boolean isExecuted(String data) {
        for (String prefix : EXECUTED_PREFIXES) {
            if (data.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 本轮语义状态：T1 执行次数、T2 执行次数、T1 首行最高分（无分数为 null） */
    record TurnState(int normalCalls, int deepCalls, Double normalMaxScore) {
    }

    @Override
    public String getToolName() {
        return TOOL_NAME;
    }

    @Override
    public String getToolDescription() {
        return "知识库深度检索：降门槛宽召回 + 重排精排，用于常规检索查不到时的补充查询";
    }
}
