package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接线测试：护栏真的挂在了执行器上——被拦的调用不会真的执行工具。
 */
class ToolCallGuardWiringTest {

    private static final String TOOL_NAME = "knowledge_search";

    private static final long TURN = 1_700_000_000_000L;

    private final AtomicInteger executions = new AtomicInteger();

    private final XiaoZhiToolCallingManager manager = XiaoZhiToolCallingManager.builder().build();

    @Test
    void secondCallInTheSameTurnNeverReachesTheTool() {
        ToolCallingChatOptions options = optionsWithCountingTool();
        List<Message> history = new ArrayList<>(List.of(new UserMessage("图书馆几点开门")));

        history = nextRound(options, history);
        assertThat(executions.get()).as("第一次应真的执行").isEqualTo(1);

        history = nextRound(options, history);

        assertThat(executions.get()).as("第二次被拦，工具体不得执行").isEqualTo(1);
        ToolResponseMessage last = (ToolResponseMessage) history.get(history.size() - 1);
        assertThat(last.getResponses()).hasSize(1);
        assertThat(last.getResponses().get(0).responseData()).contains("达到上限").contains(TOOL_NAME);
    }

    @Test
    void differentTurnGetsAFreshQuota() {
        ToolCallingChatOptions options = optionsWithCountingTool();
        List<Message> history = new ArrayList<>(List.of(new UserMessage("图书馆几点开门")));

        history = nextRound(options, history);
        assertThat(executions.get()).isEqualTo(1);

        // 新一轮：换一个轮次号，等价于用户又发了一条消息
        ToolCallingChatOptions nextTurn = optionsWithCountingTool(TURN + 1);
        nextRound(nextTurn, List.of(new UserMessage("那周末呢")));

        assertThat(executions.get()).as("新一轮额度重置，应真的执行").isEqualTo(2);
    }

    private List<Message> nextRound(ToolCallingChatOptions options, List<Message> history) {
        ToolExecutionResult result = manager.executeToolCalls(new Prompt(history, options), toolCallResponse());
        return result.conversationHistory();
    }

    private ToolCallingChatOptions optionsWithCountingTool() {
        return optionsWithCountingTool(TURN);
    }

    private ToolCallingChatOptions optionsWithCountingTool(long turnId) {
        return ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(countingToolCallback()))
                .toolContext(ToolSession.CONTEXT_OWNER_ID, "device-a")
                .toolContext(ToolSession.CONTEXT_TURN_ID, turnId)
                .build();
    }

    private ToolCallback countingToolCallback() {
        return new ToolCallback() {

            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(TOOL_NAME)
                        .description("计数用检索工具")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                executions.incrementAndGet();
                return "知识库命中 1 条（最高相似度 0.81）：图书馆 8:00 开门";
            }
        };
    }

    private static ChatResponse toolCallResponse() {
        return ChatResponse.builder()
                .generations(List.of(new Generation(toolCallAssistantMessage())))
                .build();
    }

    private static AssistantMessage toolCallAssistantMessage() {
        return AssistantMessage.builder()
                .content("")
                .properties(Map.of())
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", TOOL_NAME, "{\"query\":\"开门时间\"}")))
                .build();
    }
}
