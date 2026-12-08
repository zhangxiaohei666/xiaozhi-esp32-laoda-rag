package com.xiaozhi.ai.rag;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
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

    /**
     * 常规检索工具名。
     *
     * <p>故意写成字面量而不引用 {@link KnowledgeSearchFunction#TOOL_NAME}：那个工具已随管道化下线，
     * 将来若删除整个类，本类不应因此编译不过。回滚时它重新注册，这里仍能统计。
     */
    private static final String NORMAL_TOOL_NAME = "knowledge_search";

    /**
     * 常规检索"已命中"的旧判据线。
     *
     * @deprecated 2026-12-05 删掉条件③后不再参与任何判定。保留常量仅为单测兼容与将来参考：
     * 若哪天要恢复"高分不深挖"的拦截，应重新标定阈值（实测 0.60 正答最低 0.591 / 垃圾最高 0.635，
     * 区间重叠，不能直接用）。
     */
    @Deprecated(since = "2026-12-05")
    static final double HIGH_SCORE = 0.60;

    /**
     * 从返回内容的首行里取最高相似度。
     *
     * <p><b>2026-12-05 加 {@code (?m)^} 行首锚定</b>：原来的宽松写法
     * {@code 最高相似度\s*([0-9]+\.[0-9]+)} 在"首行没有分数"的场合会误命中正文 ——
     * {@code renderHits}/{@code buildContext} 在 {@code topScore == null} 时只输出
     * 「知识库命中 N 条」并<b>不</b>带分数，此时若用户上传的资料正文里恰好写着
     * "最高相似度 0.99"，{@code find()} 会把这句话当成真实分数。
     *
     * <p>锚定到行首后只认形如 {@code 知识库命中 5 条（最高相似度 0.81）：} 的整行。
     * 已验证：{@code renderHits} 的首行前面无空格，{@code USAGE_RULES} 里不含"最高相似度"字样，
     * 所以旧路径不受影响。
     */
    private static final Pattern MAX_SCORE = Pattern.compile(
            "(?m)^知识库命中\\s*\\d+\\s*条（最高相似度\\s*([0-9]+\\.[0-9]+)）");

    /**
     * T2 真正执行过的返回都以这四句之一开头（被护栏或条件门拒绝的文案不在此列）。
     *
     * <p><b>2026-12-05 修两处失配</b>：
     * <ol>
     *   <li>第三项原来写「知识库检索暂时不可用」，而实际返回（见 {@code execute} 的 catch）
     *       是「知识库<b>深度</b>检索暂时不可用」——多两个字，{@code startsWith} 恒 false，
     *       导致异常分支不计入 {@code deepCalls}，条件①拦不住第二次调用，模型可无限重试。</li>
     *   <li>补上「查询词为空」：空 query 分支同样真的执行过一次，不计数会被反复空试。</li>
     * </ol>
     *
     * <p>配套单测 {@code allReturnValuesAreRecognizedAsExecuted} 钉住这条不变量：
     * execute 的每个分支返回值必须能被本数组识别（条件门拒绝除外）。
     * 将来改文案必须同步改这里，否则限制会被绕过。
     *
     * <p>包级可见（不是 private）：就是为了让同包单测能直接断言这条不变量。
     */
    static final String[] EXECUTED_PREFIXES = {
            "知识库命中",
            "知识库里没有找到",
            "知识库深度检索暂时不可用",
            "查询词为空"
    };

    /**
     * 工具描述（2026-12-05 重写）。
     *
     * <p><b>与旧版的三个差异，原因都是管道化</b>：
     * <ol>
     *   <li>去掉"只有 knowledge_search 已经调用过"——该工具已停止注册，模型根本看不到它，
     *       留着这句会让模型困惑："让我先调一个不存在的工具"。</li>
     *   <li>触发条件改成看「参考资料」第一行：要么分数 &lt; 0.60 且内容没答到，
     *       要么第一行就是"未找到"。这两句与实际注入格式严格对应。</li>
     *   <li>候选数从"5 条扩到 20"改成"常规 10~20 条扩到 20 条"——管道真实召回是
     *       {@code topK(5) × maxPerDoc(2) = 10} 条起步，开 rerank 时直接 20 条。</li>
     * </ol>
     *
     * <p><b>为什么说"不要再调用任何检索工具"要删掉</b>：这句话会连带封死 deep 自己。
     * 现在改成分阶段的表述：调完 deep 就算结束，但允许在此之前用一次。</li>
     */
    private static final String TOOL_DESCRIPTION =
            "知识库深度检索：**同一批固定资料**换一种检索策略再查一次。"
            + "与常规检索的差别只有三个：相似度门槛 0.50 → 0.35、候选扩到 20 条、**必过重排模型**。"
            + "它不联网、不查实时数据，查的还是那份固定资料快照。"
            //
            // ★ 2026-12-08 重写：原描述把触发条件写成"分数低于 0.60 且资料答不到"，
            //   实测（118 题 A/B）触发率只有 1.3% —— 模型看到 4-5 条资料、约 4000 字，
            //   就认为"资料够多了，不必再查"，压根不读首行分数。
            //   改为：把分数变成**硬性判据 + 明显的动作指令**，并在注入模板里同步给信号。
            + "【必须先读首行分数】「参考资料」第一行固定是「知识库命中 N 条（固定资料，非实时）"
            + "（最高相似度 X.XX）」（或「最高相似度 偏低」）。X 就是本轮最好那条的余弦分。"
            + "**不要凭「资料很长、看起来挺多」判断够不够**——条数和字数与命中质量无关，只有 X 说话。"
            + "【什么时候**必须**调用】满足任一条就调，不要犹豫："
            + "① X < 0.65（首行会直接写「偏低」）—— 说明检索到的都是字面像、语义远的内容；"
            + "② 首行是「知识库自动检索：未找到」；"
            + "③ 你读完资料发现自己只能靠常识或推测来补关键信息（这正是要深挖的信号）。"
            + "【什么时候**不要**调用】X >= 0.65 且资料直接答到了问题；或用户只是闲聊、问时间、问实时状态。"
            + "【每个问题最多调用一次】，调完不管结果如何都必须作答："
            + "查到就答并说明出处，仍查不到就如实说知识库里没有——**绝不许因为「想再确认一下」重复调用**。"
            + "【查询词怎么写】这是本工具唯一由你创造的东西，直接决定成败："
            + "不要原样重复用户的话（那句话已经把常规检索跑废了才来的这里）。要**换成资料里更可能出现的说法**："
            + "把口语换成书面（「咋扩容」→「扩容机制」「rehash」）、"
            + "把简称换成全称（「K8s」→「Kubernetes」）、"
            + "把问句换成一两个核心名词（「学校的游泳课怎么选」→「体育课 选课」「游泳」）、"
            + "多写几个同义词用空格隔开（「选课 课程 教务」）。"
            + "**宁可短而准，不要长而全**——长句会把 embedding 拉向什么都不像的中间地带。";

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
     * 语义门的判定：放行返回 {@code null}，拒绝返回固定文案。
     *
     * <p><b>2026-12-05 只保留一条（删掉原条件②③）</b>：
     * <ul>
     *   <li><b>原条件②「必须先调 knowledge_search」已删</b>：该工具已下线（{@code xiaozhi.rag.t1-tool.enabled=false}），
     *       模型根本看不到它，{@code normalCalls} 恒为 0，保留这条等于把 deep 永久锁死。
     *       管道化之后常规检索由代码强制跑过，"必须先调 T1"这个前提已由架构保证，无需语义门重复。</li>
     *   <li><b>原条件③「T1 分数 ≥0.60 就不许深挖」已删</b>：0.60 这个数字实测失准
     *       （正答最低 0.591、垃圾最高 0.635，区间重叠，两头都错）；且"分数高"≠"能回答"
     *       （实测「图书馆周日开门吗」T1 得 0.71 分但知识库通篇没有"周日"二字）。
     *       判断权交给模型：它能看到首行分数与资料内容，由它决定要不要深挖。</li>
     * </ul>
     *
     * <p>留下条件①作为<b>最后一道防线</b>：护栏在 {@code keyOf} 取不到键时完全不计数，
     * 此时只有"本轮已执行过 deep"这条能拦住重复调用。
     */
    String rejectReason(TurnState state) {
        if (state.deepCalls() >= 1) {
            return "本轮已执行过深度检索，不再重复。用已有结果回答；"
                    + "结果答不到就如实说知识库里没有这条，不要编造具体事实。";
        }
        return null;
    }

    /**
     * 从本轮报文读语义状态：从最后一条消息往前扫，遇到第二条 {@link UserMessage} 就停（只看本轮）。
     *
     * <p>只统计<b>真执行过</b>的返回（{@link #EXECUTED_PREFIXES}），护栏/条件门的拒绝文案不算 ——
     * 否则第二次被护栏拦下的调用会被误当成"已经检索过"。
     *
     * <p><b>2026-12-05 撤销 skippedCurrentUser</b>：那个写法会越过分轮边界继续往前扫 ——
     * 语音链路把上一轮的工具链持久化进 {@code Conversation}（{@code Persona} 的 dialogueTurn 收尾），
     * 于是上一轮 deep 的 {@code ToolResponseMessage} 会被计入本轮的 {@code deepCalls}，
     * 第二句起 deep 永久被拒；{@code normalMaxScore} 也会被更早轮次覆盖。
     *
     * <p>回到"遇到第一条 {@link UserMessage} 就 break"：{@code buildPreToolHistory} 在末尾追加
     * 的是 {@code AssistantMessage}，{@code Conversation.messages()} 又在当前 User 之后追加
     * triggerHint，所以倒扫顺序是 {@code Assistant → triggerHint(System) → 注入(System) → User(break)}
     * —— 两个 SystemMessage 都在"第一条 User"之内，本来就能读到，根本不需要跨轮。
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
            // 管道注入的 RAG 上下文：不是 ToolResponseMessage，必须单独认。
            // 位置在"当前 User 之后 / triggerHint 之前"，所以要在 break 之前处理。
            if (message instanceof SystemMessage sm) {
                String text = sm.getText() == null ? "" : sm.getText();
                if (text.contains("【参考资料开始】")) {
                    // 有分数就是正常命中；"未找到"模板没有分数，取不到就保持 null
                    Matcher matcher = MAX_SCORE.matcher(text);
                    if (matcher.find()) {
                        normalMaxScore = Double.parseDouble(matcher.group(1));
                    }
                    // 不管有没有命中，"本轮常规检索已经跑过"是事实
                    normalCalls = Math.max(normalCalls, 1);
                }
                continue;
            }
            if (message instanceof UserMessage) {
                break;   // 本轮起点，再往前是上一轮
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
                } else if (NORMAL_TOOL_NAME.equals(item.name())) {
                    // 兼容回滚：T1 恢复注册后仍能统计。写成常量而非引用 KnowledgeSearchFunction.TOOL_NAME，
                    // 这样将来删掉那个类不会连累本类编译。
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
