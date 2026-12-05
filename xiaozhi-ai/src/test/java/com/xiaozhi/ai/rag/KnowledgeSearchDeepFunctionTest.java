package com.xiaozhi.ai.rag;

import com.xiaozhi.ai.tool.ToolCallGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 钉住 knowledge_search_deep 的四条件硬门与渲染契约。
 *
 * <p>四个条件按顺序：已执行过 deep → 没调过 T1 → T1 高分(≥0.60) → 其余放行。
 * 状态只从本轮 {@code ToolResponseMessage} 读，因此测试用真实的 {@link ToolContext}
 * 加伪造的报文来驱动 —— 这同时锁住"报文格式变了条件门就失效"的风险。
 *
 * <p>与 {@link ToolCallGuard} 的配额是两套东西：这里测语义门（含"被语义门拒掉要退配额"），
 * 护栏自己的计数规则在 {@code ToolCallGuardTest} 里测。
 */
class KnowledgeSearchDeepFunctionTest {

    private static final String T1 = KnowledgeSearchFunction.TOOL_NAME;
    private static final String T2 = KnowledgeSearchDeepFunction.TOOL_NAME;

    // ── 报文构造 ───────────────────────────────────────────────────────────

    private static ToolResponseMessage resp(String toolName, String data) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-" + toolName, toolName, data)))
                .build();
    }

    /** T1 正常命中（首行带最高分） */
    private static ToolResponseMessage t1Hits(double topScore) {
        return resp(T1, "知识库命中 1 条（最高相似度 " + String.format("%.2f", topScore) + "）：\n\n[1] (相似度 "
                + String.format("%.2f", topScore) + ") 《规则》\n内容");
    }

    /** T1 查空 */
    private static ToolResponseMessage t1Empty() {
        return resp(T1, "知识库里没有找到与「某某」相关的资料。可以换个更具体的查询词交给 knowledge_search_deep。");
    }

    /** T2 已执行过一次（返回格式与 T1 一致，靠 tool name 区分） */
    private static ToolResponseMessage t2Executed() {
        return resp(T2, "知识库命中 1 条（最高相似度 0.41）：\n\n[1] (相似度 0.41) 《某》\n内容");
    }

    private static ToolContext turn(Message... messages) {
        return new ToolContext(Map.of(ToolContext.TOOL_CALL_HISTORY, List.of(messages)));
    }

    /** 一轮对话的起点（扫描到它就停，之前的属于上一轮） */
    private static UserMessage ask() {
        return new UserMessage("图书馆办借书证要带什么");
    }

    private static Document doc(double score, String title, String text) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("title", title);
        Document.Builder builder = Document.builder().text(text).metadata(metadata);
        builder.score(score);
        return builder.build();
    }

    // ── 用例 ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("2026-12-05：没调过 T1 也放行 —— 条件②已删（T1 下线，管道已保证查过）")
    void passesWhenNormalNeverCalled() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.45, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask()));

        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("2026-12-05：T1 高分（0.81）也放行 —— 条件③已删（0.60 实测失准，判断权交模型）")
    void passesWhenNormalAlreadyHit() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.62, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask(), t1Hits(0.81)));

        // 不再返回"无需深度检索"，而是真的去深挖（"分数高"≠"能回答"）
        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("条件④：T1 查空 → 放行，真的调 searchDeep")
    void passesWhenNormalEmpty() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.42, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask(), t1Empty()));

        assertThat(result).contains("知识库命中 1 条").contains("0.42");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("条件④：T1 低分（0.55 < 0.60）→ 放行")
    void passesWhenNormalLowScore() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.58, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask(), t1Hits(0.55)));

        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("条件①：本轮已执行过 T2 → 第二次拒绝（理由优先于条件②③）")
    void rejectsSecondDeepCall() {
        RetrievalService retrieval = mock(RetrievalService.class);
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask(), t1Empty(), t2Executed()));

        assertThat(result).contains("本轮已执行过深度检索");
        verifyNoInteractions(retrieval);
    }

    @Test
    @DisplayName("护栏的拒绝文案不算“执行过”：T1 被护栏拦下时不计数（但条件②已删，仍放行）")
    void guardRejectionDoesNotCountAsExecution() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.45, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        ToolResponseMessage guardReject = resp(T1,
                "本轮已调用 knowledge_search 1 次，达到上限。请基于上面已返回的结果回答；信息不足就如实告诉用户，不要重复调用同一工具。");

        String result = fn.execute("图书馆办证", 1, turn(ask(), guardReject));

        // 护栏拒绝文案不计入执行 → 语义门不拦（条件①靠的是真执行过）
        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("检索异常：吞掉并返回降级文案，绝不抛给对话链路")
    void retrievalExceptionIsSwallowed() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenThrow(new RuntimeException("Qdrant 挂了"));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, turn(ask(), t1Empty()));

        assertThat(result).contains("深度检索暂时不可用");
        assertThat(result).doesNotContain("Exception");
    }

    @Test
    @DisplayName("网页链路（无 ownerId，只有报文）：条件门照常生效，不能 fail-closed")
    void worksWithoutOwnerId() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.40, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        // 只有 TOOL_CALL_HISTORY，没有 ownerId / 轮次号 —— 就是网页聊天的 toolContext
        String result = fn.execute("图书馆办证", null, turn(ask(), t1Empty()));

        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", null);
    }

    @Test
    @DisplayName("空 toolContext：不 NPE，且条件门不拦截（条件②已删）")
    void emptyToolContextIsSafe() {
        RetrievalService retrieval = mock(RetrievalService.class);
        when(retrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.45, "某规则", "内容")));
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, mock(ToolCallGuard.class));

        String result = fn.execute("图书馆办证", 1, new ToolContext(Map.of()));

        assertThat(result).contains("知识库命中 1 条");
        verify(retrieval).searchDeep("图书馆办证", 1);
    }

    @Test
    @DisplayName("空结果与降级文案都不许出现「按你自己的知识回答」（编造的许可证）")
    void noFabricationLicenseInFallback() {
        RetrievalService empty = mock(RetrievalService.class);
        when(empty.searchDeep(anyString(), any())).thenReturn(List.of());
        // 空结果是终局：必须说"没有这条"，不许让模型自己答
        assertThat(new KnowledgeSearchDeepFunction(empty, mock(ToolCallGuard.class))
                .execute("图书馆办证", 1, turn(ask(), t1Empty())))
                .doesNotContain("你自己的知识")
                .contains("不许凭记忆编造");

        RetrievalService broken = mock(RetrievalService.class);
        when(broken.searchDeep(anyString(), any())).thenThrow(new RuntimeException("Qdrant 挂了"));
        assertThat(new KnowledgeSearchDeepFunction(broken, mock(ToolCallGuard.class))
                .execute("图书馆办证", 1, turn(ask(), t1Empty())))
                .doesNotContain("你自己的知识")
                .contains("不要凭记忆编造");
    }

    @Test
    @DisplayName("渲染与 T1 完全一致（模型的 0.60 判据不许因工具不同而漂移）")
    void rendersExactlyLikeNormalSearch() {
        List<Document> hits = List.of(doc(0.72, "图书馆使用规则", "周一至周日 8:00-22:00 开放。"));
        RetrievalService deepRetrieval = mock(RetrievalService.class);
        when(deepRetrieval.searchDeep(anyString(), any())).thenReturn(hits);
        RetrievalService normalRetrieval = mock(RetrievalService.class);
        when(normalRetrieval.searchRaw(anyString(), any())).thenReturn(hits);

        String deep = new KnowledgeSearchDeepFunction(deepRetrieval, mock(ToolCallGuard.class))
                .execute("开馆时间", 1, turn(ask(), t1Empty()));
        String normal = new KnowledgeSearchFunction(normalRetrieval).execute("开馆时间", 1);

        assertThat(deep).isEqualTo(normal);
    }

    @Test
    @DisplayName("条件①拒绝时退还护栏配额（只对'可改正'的拒绝有意义）")
    void gateRejectionRefundsGuardQuota() {
        RetrievalService retrieval = mock(RetrievalService.class);
        ToolCallGuard guard = mock(ToolCallGuard.class);
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(retrieval, guard);
        // 条件①：本轮已执行过 deep → 拒绝
        ToolContext ctx = turn(ask(), t1Empty(), t2Executed());

        String result = fn.execute("图书馆办证", 1, ctx);

        assertThat(result).contains("本轮已执行过深度检索");
        verify(guard).refund(ctx.getContext(), "knowledge_search_deep");
        verifyNoInteractions(retrieval);
    }

    @Test
    @DisplayName("不变量：execute 每个分支的返回值都必须被识别为「已执行」（否则限制被绕过）")
    void allReturnValuesAreRecognizedAsExecuted() {
        // 2026-12-05 修过两处失配（「知识库检索」vs「知识库深度检索」、漏了「查询词为空」）。
        // 用字符串前缀判断"是否执行过"本身是脆弱的：文案一改就失配，
        // 后果是 deep 不计数 → 条件①失效 → 模型可无限重试。这条测试钉住这个不变量。
        RetrievalService hitsRetrieval = mock(RetrievalService.class);
        when(hitsRetrieval.searchDeep(anyString(), any())).thenReturn(List.of(doc(0.42, "某规则", "内容")));
        RetrievalService emptyRetrieval = mock(RetrievalService.class);
        when(emptyRetrieval.searchDeep(anyString(), any())).thenReturn(List.of());
        RetrievalService brokenRetrieval = mock(RetrievalService.class);
        when(brokenRetrieval.searchDeep(anyString(), any())).thenThrow(new RuntimeException("Qdrant 挂了"));

        Map<String, String> branches = new LinkedHashMap<>();
        branches.put("有命中", new KnowledgeSearchDeepFunction(hitsRetrieval, mock(ToolCallGuard.class))
                .execute("图书馆办证", 1, turn(ask(), t1Empty())));
        branches.put("空结果", new KnowledgeSearchDeepFunction(emptyRetrieval, mock(ToolCallGuard.class))
                .execute("图书馆办证", 1, turn(ask(), t1Empty())));
        branches.put("检索异常", new KnowledgeSearchDeepFunction(brokenRetrieval, mock(ToolCallGuard.class))
                .execute("图书馆办证", 1, turn(ask(), t1Empty())));
        branches.put("空查询词", new KnowledgeSearchDeepFunction(hitsRetrieval, mock(ToolCallGuard.class))
                .execute("", 1, turn(ask(), t1Empty())));

        for (Map.Entry<String, String> e : branches.entrySet()) {
            boolean executed = false;
            for (String prefix : KnowledgeSearchDeepFunction.EXECUTED_PREFIXES) {
                if (e.getValue().startsWith(prefix)) {
                    executed = true;
                    break;
                }
            }
            assertThat(executed)
                    .as("分支「%s」的返回值必须以 EXECUTED_PREFIXES 之一开头，否则不会计入本轮已执行：%s",
                            e.getKey(), e.getValue())
                    .isTrue();
        }
    }

    @Test
    @DisplayName("工具名、描述与注册都成立（缺 inputType 曾让整批注册失败）")
    void toolIdentityAndRegistration() {
        KnowledgeSearchDeepFunction fn = new KnowledgeSearchDeepFunction(mock(RetrievalService.class), mock(ToolCallGuard.class));
        com.xiaozhi.ai.tool.session.ToolSession session =
                mock(com.xiaozhi.ai.tool.session.ToolSession.class);
        when(session.getUserId()).thenReturn(2);

        var callback = fn.getFunctionCallTool(session);

        assertThat(fn.getToolName()).isEqualTo("knowledge_search_deep");
        assertThat(fn.getToolDescription()).contains("深度检索");
        assertThat(callback).isNotNull();
        assertThat(callback.getToolDefinition().name()).isEqualTo("knowledge_search_deep");
        // 2026-12-05：描述改指向「参考资料」第一行的两种形态，不再提 knowledge_search 工具
        // （那个工具已停止注册，模型看不到它）。这里钉住新的触发口径。
        assertThat(callback.getToolDefinition().description())
                .contains("参考资料")
                .contains("知识库命中")
                .contains("知识库自动检索：未找到");
        verify(session).getUserId();
    }
}
