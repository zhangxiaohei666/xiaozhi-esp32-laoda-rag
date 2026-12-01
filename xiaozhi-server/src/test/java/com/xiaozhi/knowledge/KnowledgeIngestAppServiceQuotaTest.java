package com.xiaozhi.knowledge;

import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import com.xiaozhi.knowledge.service.KnowledgeDocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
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

    /**
     * 2026-12-01 补：create() 现在第一步是 resolveTargetKb()，强依赖库账本。
     * 不注入这个 mock 会直接 NPE，测不到配额逻辑。
     */
    @Mock
    private KnowledgeBaseService knowledgeBaseService;

    private KnowledgeIngestAppService appService;

    @BeforeEach
    void setUp() {
        appService = new KnowledgeIngestAppService();
        ReflectionTestUtils.setField(appService, "knowledgeDocService", knowledgeDocService);
        ReflectionTestUtils.setField(appService, "knowledgeAccessGuard", knowledgeAccessGuard);
        ReflectionTestUtils.setField(appService, "knowledgeBaseService", knowledgeBaseService);
    }

    @Test
    void rejectsTwentyFirstPrivateDocumentBeforeAnyWrite() {
        // 普通用户未指定库 → 落自己的私人库（库号 2）
        KnowledgeBaseBO privateKb = new KnowledgeBaseBO();
        privateKb.setId(2L);
        privateKb.setScope(KnowledgeBaseBO.SCOPE_PRIVATE);
        privateKb.setOwnerId(USER_ID);
        privateKb.setEnabled(KnowledgeBaseBO.ENABLED_YES);

        when(knowledgeAccessGuard.isAdmin()).thenReturn(false);
        when(knowledgeBaseService.getOrCreatePrivate(USER_ID)).thenReturn(privateKb);
        when(knowledgeDocService.findByKbAndHash(anyLong(), anyString())).thenReturn(null);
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
