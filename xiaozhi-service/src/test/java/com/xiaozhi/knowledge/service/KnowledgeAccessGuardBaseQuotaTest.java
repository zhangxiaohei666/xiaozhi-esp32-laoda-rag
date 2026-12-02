package com.xiaozhi.knowledge.service;

import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.UnauthorizedException;
import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.knowledge.service.impl.KnowledgeBaseServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

/**
 * 知识库鉴权：一个 owner 一个私有库 + admin 可见性（2026-12-03）。
 *
 * <p>为什么钉住这两条：
 * <ul>
 *   <li>数量约束落点是 Guard（"以后放宽只改一处"），那一处必须有用例；</li>
 *   <li>admin 看别人私有库曾被 404 拦住，与 assertCanManageKb 自相矛盾 ——
 *       这个矛盾只在管理员真去点别人的库时才暴露，回归测试是唯一的防线。</li>
 * </ul>
 *
 * <p>{@code isAdmin()} 读的是 Sa-Token 的会话，单测里没有会话上下文，
 * 所以用 spy 把它替换掉，其余逻辑走真实实现。
 */
class KnowledgeAccessGuardBaseQuotaTest {

    private KnowledgeAccessGuard guard(boolean admin, List<Long> existingPrivateKbIds) {
        KnowledgeBaseServiceImpl baseService = mock(KnowledgeBaseServiceImpl.class);
        when(baseService.privateKbIdsOf(anyInt())).thenReturn(existingPrivateKbIds);

        KnowledgeAccessGuard guard = spy(new KnowledgeAccessGuard());
        // 库表入口是 @Resource 注入的，单测里手动塞进去
        ReflectionTestUtils.setField(guard, "knowledgeBaseService", baseService);
        doReturn(admin).when(guard).isAdmin();
        return guard;
    }

    // ---------------- 一个 owner 一个私有库 ----------------

    @Test
    void normalUserWithPrivateKbAlreadyCannotCreateAnother() {
        KnowledgeAccessGuard g = guard(false, List.of(2L));

        assertThatThrownBy(() -> g.assertCanAddBase(7, "private"))
                .isInstanceOf(OperationFailedException.class)
                .hasMessageContaining("只能有一个私有知识库");
    }

    @Test
    void normalUserWithoutPrivateKbCanCreateFirst() {
        KnowledgeAccessGuard g = guard(false, List.of());

        assertThatCode(() -> g.assertCanAddBase(7, "private")).doesNotThrowAnyException();
    }

    @Test
    void adminIsNotLimitedByBaseQuota() {
        // 管理员不受限：他要维护公共库，将来也可能按业务分多个
        KnowledgeAccessGuard g = guard(true, List.of(2L, 3L));

        assertThatCode(() -> g.assertCanAddBase(1, "private")).doesNotThrowAnyException();
    }

    @Test
    void anonymousCannotCreatePrivateKb() {
        KnowledgeAccessGuard g = guard(false, List.of());

        assertThatThrownBy(() -> g.assertCanAddBase(null, "private"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("匿名用户不能建库");
    }

    // ---------------- admin 看别人私有库 ----------------

    @Test
    void adminCanSeeAnyPrivateKb() {
        // 2026-12-03 修：此前 admin 看别人私有库抛 404，与 assertCanManageKb 放行自相矛盾
        KnowledgeAccessGuard g = guard(true, List.of());

        assertThatCode(() -> g.assertCanSeeKb(privateKbOf(999, 2L), 999))
                .doesNotThrowAnyException();
    }

    @Test
    void normalUserCannotSeeOthersPrivateKb() {
        KnowledgeAccessGuard g = guard(false, List.of());

        assertThatThrownBy(() -> g.assertCanSeeKb(privateKbOf(999, 2L), 7))
                .hasMessageContaining("知识库不存在");
    }

    @Test
    void ownerCanSeeOwnPrivateKb() {
        KnowledgeAccessGuard g = guard(false, List.of());

        assertThatCode(() -> g.assertCanSeeKb(privateKbOf(7, 2L), 7)).doesNotThrowAnyException();
    }

    private static KnowledgeBaseBO privateKbOf(int ownerId, long id) {
        KnowledgeBaseBO kb = new KnowledgeBaseBO();
        kb.setId(id);
        kb.setOwnerId(ownerId);
        kb.setScope(KnowledgeBaseBO.SCOPE_PRIVATE);
        kb.setName("测试私有库");
        return kb;
    }
}
