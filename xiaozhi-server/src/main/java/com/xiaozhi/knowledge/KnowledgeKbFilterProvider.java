package com.xiaozhi.knowledge;

import com.xiaozhi.ai.rag.KbFilterProvider;
import com.xiaozhi.knowledge.service.KnowledgeAccessGuard;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把「这个用户能看哪些库」喂给 RAG 检索层（{@link KbFilterProvider} 的 server 侧实现）。
 *
 * <p><b>为什么实现放在 server 模块</b>：算可见库要同时看到库表（service 模块）和登录身份
 * （Sa-Token，web 层）。只有 server 模块能同时看到两边，ai 模块看不到。
 *
 * <p><b>红线：本类绝不向上抛异常</b>。检索链路的设计前提是"RAG 坏了也不能影响对话"，
 * 这里若把库表异常抛出去，一次数据库抖动就会让所有回答丢失参考资料。
 * 出错时按"看不到任何库"处理（fail-closed），最多是这一轮不引用资料，不会越权。
 */
@Slf4j
@Component
public class KnowledgeKbFilterProvider implements KbFilterProvider {

    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    @Resource
    private KnowledgeAccessGuard knowledgeAccessGuard;

    @Override
    public List<Long> visibleKbIds(Integer userId) {
        // 管理员判定单独包一层：语音链路没有 HTTP 请求上下文时 Sa-Token 可能抛未登录，
        // 那种情况下按"普通用户"算（仍能看公共库 + 自己名下的库），不能整体失败。
        boolean admin;
        try {
            admin = knowledgeAccessGuard.isAdmin();
        } catch (Exception e) {
            log.debug("判定管理员失败，按普通用户处理: {}", e.getMessage());
            admin = false;
        }
        try {
            List<Long> kbIds = knowledgeBaseService.visibleKbIds(userId, admin);
            log.debug("检索可见库: userId={}, admin={}, kbIds={}", userId, admin, kbIds);
            return kbIds;
        } catch (Exception e) {
            log.warn("解析可见库失败，本轮检索按无结果处理（fail-closed）: {}", e.getMessage());
            return List.of();
        }
    }
}
