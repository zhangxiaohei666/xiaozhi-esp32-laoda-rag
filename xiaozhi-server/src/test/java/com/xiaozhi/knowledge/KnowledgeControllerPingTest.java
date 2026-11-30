package com.xiaozhi.knowledge;

import com.xiaozhi.ai.rag.QdrantRagService;
import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.support.ControllerTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 钉住 /api/knowledge/ping 的分级返回：
 * 管理员拿全量诊断，普通用户只能拿到 available / message，绝不带 Qdrant 地址、集合名、
 * 点数、embedding 配置或异常摘要。
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeControllerPingTest extends ControllerTestSupport {

    @Mock
    private QdrantRagService qdrantRagService;

    @Mock
    private KnowledgeAccessGuard knowledgeAccessGuard;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        KnowledgeController controller = new KnowledgeController();
        ReflectionTestUtils.setField(controller, "qdrantRagService", qdrantRagService);
        ReflectionTestUtils.setField(controller, "knowledgeAccessGuard", knowledgeAccessGuard);
        mockMvc = buildMockMvc(controller);
    }

    @Test
    void adminGetsFullDiagnostics() throws Exception {
        when(knowledgeAccessGuard.isAdmin()).thenReturn(true);
        when(qdrantRagService.ping()).thenReturn(fullPing(true));

        mockMvc.perform(get("/api/knowledge/ping"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.qdrantAddress").value("127.0.0.1:6334"))
            .andExpect(jsonPath("$.data.collection").value("xiaozhi_knowledge"))
            .andExpect(jsonPath("$.data.pointsCount").value(192));
    }

    @Test
    void normalUserOnlyGetsAvailability() throws Exception {
        when(knowledgeAccessGuard.isAdmin()).thenReturn(false);
        when(qdrantRagService.ping()).thenReturn(fullPing(true));

        mockMvc.perform(get("/api/knowledge/ping"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.available").value(true))
            .andExpect(jsonPath("$.data.message").value("知识库可用"))
            .andExpect(jsonPath("$.data.qdrantAddress").doesNotExist())
            .andExpect(jsonPath("$.data.collection").doesNotExist())
            .andExpect(jsonPath("$.data.pointsCount").doesNotExist())
            .andExpect(jsonPath("$.data.embeddingApiUrl").doesNotExist())
            .andExpect(jsonPath("$.data.note").doesNotExist())
            .andExpect(jsonPath("$.data.hint").doesNotExist());
    }

    @Test
    void normalUserSeesUnavailableWithoutInternalReason() throws Exception {
        when(knowledgeAccessGuard.isAdmin()).thenReturn(false);
        Map<String, Object> broken = fullPing(false);
        broken.put("note", "集合不存在：UNAVAILABLE: io exception to 127.0.0.1:6334");
        when(qdrantRagService.ping()).thenReturn(broken);

        mockMvc.perform(get("/api/knowledge/ping"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.available").value(false))
            .andExpect(jsonPath("$.data.message").value("知识库暂不可用，请联系管理员"))
            .andExpect(jsonPath("$.data.note").doesNotExist());
    }

    private static Map<String, Object> fullPing(boolean healthy) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", true);
        data.put("qdrantAddress", "127.0.0.1:6334");
        data.put("collection", "xiaozhi_knowledge");
        data.put("qdrantReachable", healthy);
        data.put("collectionExists", healthy);
        data.put("pointsCount", 192L);
        data.put("vectorSize", 1024);
        data.put("embeddingConfigured", true);
        data.put("embeddingApiUrl", "https://dashscope.aliyuncs.com/compatible-mode");
        return data;
    }
}
