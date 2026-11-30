package com.xiaozhi.knowledge;

import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.knowledge.service.KnowledgeDocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 私人资料 20 份配额的拦截点。
 *
 * <p>只钉「第 21 份在落盘前被拒」这一条：失败发生在配额判断，
 * 后面的原文落盘 / 解析向量化都不应该被触达。
 */
@ExtendWith(MockitoExtension.class)
class KnowledgeIngestAppServiceQuotaTest {

    private static final int USER_ID = 7;

    @Mock
    private KnowledgeDocService knowledgeDocService;

    @Mock
    private KnowledgeAccessGuard knowledgeAccessGuard;

    private KnowledgeIngestAppService appService;

    @BeforeEach
    void setUp() {
        appService = new KnowledgeIngestAppService();
        ReflectionTestUtils.setField(appService, "knowledgeDocService", knowledgeDocService);
        ReflectionTestUtils.setField(appService, "knowledgeAccessGuard", knowledgeAccessGuard);
    }

    @Test
    void rejectsTwentyFirstPrivateDocumentBeforeAnyWrite() {
        when(knowledgeAccessGuard.isAdmin()).thenReturn(false);
        when(knowledgeDocService.findByOwnerAndHash(anyInt(), anyString())).thenReturn(null);
        when(knowledgeDocService.countPrivateByOwner(USER_ID))
            .thenReturn((long) KnowledgeIngestAppService.MAX_PRIVATE_DOCS);

        KnowledgeCreateReq req = new KnowledgeCreateReq();
        req.setScope("private");

        assertThatThrownBy(() -> appService.create(
            "note.txt", "hello world".getBytes(StandardCharsets.UTF_8), req, USER_ID))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("最多 20 份");

        verify(knowledgeDocService, never()).insertProcessing(org.mockito.ArgumentMatchers.any());
    }
}
