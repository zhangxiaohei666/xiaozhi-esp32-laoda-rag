package com.xiaozhi.ai.rag;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 知识库检索工具（S0，RAG 工具化第一步）：把 RAG 检索暴露为主 LLM 可自主调用的工具。
 *
 * <p><b>形态跃迁</b>：V1 的检索是每轮固定前置执行的管道（Persona/TextChatService 注入），
 * 本工具把它变成 <b>Agentic RAG</b> —— 调不调由模型看上下文决定（追问/寒暄零检索成本），
 * 检索词由主模型作为工具参数生成（自包含、天然解决多轮指代的错锚点问题）。
 *
 * <p>★ 设计红线（全部继承自 {@link RetrievalService} 的既有纪律）：
 * <ul>
 *   <li><b>userId 只从会话取</b>：{@link ToolSession#getUserId()}，绝不接受工具参数传入 ——
 *       与 {@code KnowledgeAccessGuard.currentUserId()} 同一纪律，否则可伪造归属</li>
 *   <li><b>fail-closed</b>：userId 为 null 时只查共享资料，绝不退化成"不过滤"</li>
 *   <li><b>任何异常不抛给对话链路</b>：失败按"没查到"返回，绝不打断整轮对话</li>
 * </ul>
 *
 * <p>内核复用（不重写检索逻辑，见 {@link RetrievalService#searchRaw}）：
 * 权限过滤下推 Qdrant、查询缓存（30 分钟）、两段式 rerank、每文档限额 ——
 * 与注入链路<b>同一套口径</b>，两条路径的检索质量永远一致。
 *
 * <p><b>与注入路径的差异</b>：跳过寒暄门控与规则改写 —— 工具路径里"要不要检索"已由
 * 主 LLM 决策（决定调用即判断需要查），查询词由模型生成（天然自包含），这两层 V1 设施
 * 在 Agentic 路径上是重复决策。
 *
 * <p><b>注册模式</b>：仿 {@code ChangeRoleFunction} —— 不用 @Tool 注解自动生成，
 * 而是 {@link #getFunctionCallTool} 里手工建 {@link FunctionToolCallback}，
 * 在闭包里绑定注册期捕获的 userId（Spring AI 的 @Tool 方法签名拿不到会话身份）。
 *
 * <p>放本包（ai/rag）而非 dialogue 的 function 包，依据：①内核依赖全在 xiaozhi-ai，
 * 无 dialogue 依赖；②先例 library 两工具就在 ai 包；③注册链路跨模块已验证可行。
 *
 * <p>开关：{@code xiaozhi.rag.enabled} 与检索总开关同步 —— RAG 关了工具就不注册，
 * 模型自然不会调用。计划文档：docs/02-RAG/RAG检索工具化改造计划.md
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "xiaozhi.rag.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(name = "xiaozhi.rag.t1-tool.enabled", havingValue = "true", matchIfMissing = false)
public class KnowledgeSearchFunction implements ToolsGlobalRegistry.GlobalFunction {

    /**
     * 常规检索工具名。
     *
     * <p><b>2026-12-05 起默认不注册</b>（{@code xiaozhi.rag.t1-tool.enabled=false}）：
     * 管道化之后每轮由代码直接调 {@code RetrievalService.buildInjection}，
     * 而本工具走的 {@code searchRaw} 与管道的 {@code search} 内核是同一个 {@code doSearch}，
     * 留两份等于同一件事做两遍。
     *
     * <p>类<b>不删除</b>：单测仍直接 new 它；回滚时打开开关即可恢复 Agentic 行为。
     * {@code KnowledgeSearchDeepFunction} 已改用字面量 {@code "knowledge_search"}，
     * 所以将来真要删这个类也不会连累编译。
     */
    public static final String TOOL_NAME = "knowledge_search";

    /**
     * 工具描述（2026-11-28 随 deep 工具改写）。
     *
     * <p>三处关键改动：
     * <ol>
     *   <li><b>删掉「换查询词再调一次」</b>：重试统一由 {@code knowledge_search_deep} 承担，
     *       两个入口干同一件事，模型会选错；护栏对检索类工具的配额也固定为 1 次/轮。</li>
     *   <li>低分/空结果时<b>明确指向 deep 工具</b>，而不是让模型原地重试。</li>
     *   <li>「每个问题只调用一次」写进契约，与护栏配额一致（描述与代码同一个真相）。</li>
     * </ol>
     */
    private static final String TOOL_DESCRIPTION =
            "查询校园知识库（本校的规则、时间、地点、电话、金额、数量、流程、资格、材料清单）。"
            + "何时调用：只要问题涉及本校的具体事实——开放/营业/发车时间、楼宇与地点、联系电话、"
            + "账号与密码、收费与赔偿金额、数量与名额、办理流程与所需材料、规章制度与资格条件——"
            + "就先查一遍，即使你觉得自己知道也必须查。用户说'我上传的''我的资料''上面那份'时也必须查。"
            + "不要调用：纯闲聊、常识、创作、讲道理；追问上一条回答里已经查到的内容；用户说'继续'。"
            + "每个问题只调用一次。"
            + "查询词：自包含，把'那里''第二天'换成'图书馆''2026-11-25'，保留主题词和限定词。"
            + "读结果：首行给出最高相似度，只作参考，不是采信标准。片段真的回答了用户的问题才用，"
            + "答非所问的（哪怕分数高）一律按没查到处理。"
            + "没有命中、最高分<0.60、或片段都答不到 → 用 knowledge_search_deep 换一个更具体的查询词补一次，"
            + "不要重复调用本工具；deep 若被拒，说明本轮已有高分命中，就按已命中的片段回答，答不到就如实说没查到。"
            + "任何情况下都不许编造具体的时间、数字、金额、地点、人名。"
            + "条目带发布日期时，时效性内容以日期新的为准。"
            + "边界：实时座位数据不归本工具，用 library_seat_overview。";

    private final RetrievalService retrievalService;

    public KnowledgeSearchFunction(RetrievalService retrievalService) {
        this.retrievalService = retrievalService;
    }

    @Override
    public ToolCallback getFunctionCallTool(ToolSession toolSession) {
        // 注册期绑定会话身份：userId 从 ToolSession 取（绝不接受模型/前端参数传入）。
        // userId 为 null 时工具仍注册 —— searchRaw 对 null 按 fail-closed 只查共享资料。
        Integer userId = toolSession.getUserId();
        return FunctionToolCallback
                .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> {
                    String query = params.get("query");
                    return execute(query, userId);
                })
                .description(TOOL_DESCRIPTION)
                .inputSchema("""
                        {
                            "type": "object",
                            "properties": {
                                "query": {
                                    "type": "string",
                                    "description": "自包含的检索查询词，不依赖对话上下文也能看懂"
                                }
                            },
                            "required": ["query"]
                        }
                        """)
                // ⚠️ 必须给 inputType，否则 builder.build() 抛 IllegalArgumentException: inputType cannot be null。
                // 与 ChangeRoleFunction 同一写法：闭包式 builder 不会自动推断参数类型。
                .inputType(Map.class)
                // 结果转换器：工具返回的是纯文本，需要它把返回值转成 ToolResponse 编码（同 ChangeRoleFunction）
                .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
                .build();
    }

    /**
     * 实际执行体：检索 + 渲染。异常全部吞掉（红线：不许打断对话）。
     */
    String execute(String query, Integer userId) {
        try {
            if (query == null || query.isBlank()) {
                return "查询词为空，请给出明确的检索问题。";
            }
            long start = System.nanoTime();
            List<Document> documents = retrievalService.searchRaw(query, userId);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            log.info("knowledge_search 执行: query='{}', userId={}, 命中 {} 条, 耗时 {} ms",
                    KnowledgeHitRenderer.brief(query), userId, documents.size(), elapsedMs);

            if (documents.isEmpty()) {
                return "知识库里没有找到与「" + KnowledgeHitRenderer.brief(query) + "」相关的资料。"
                        + "可以换个更具体的查询词交给 knowledge_search_deep。"
                        + "若深度检索也没有：直接告诉用户知识库里没有这条，可以给方向性建议（比如该问哪个部门），"
                        + "但不许编造具体的时间、数字、金额、地点、人名。";
            }
            return KnowledgeHitRenderer.renderHits(documents);
        } catch (Exception e) {
            log.warn("knowledge_search 执行失败，本轮按未查到处理: {}", e.getMessage());
            return "知识库检索暂时不可用。告诉用户资料暂时查不到，稍后再试；"
                    + "不要凭记忆编造具体的时间、数字、金额、地点、人名。";
        }
    }

    @Override
    public String getToolName() {
        return TOOL_NAME;
    }

    @Override
    public String getToolDescription() {
        return "查询校园知识库（静态资料：图书馆规则、办事流程、通知、常见问题）";
    }
}
