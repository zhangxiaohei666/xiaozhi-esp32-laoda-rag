package com.xiaozhi.knowledge.service;

import com.xiaozhi.common.port.KbFilterProvider;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把「这个用户能看哪些库」喂给 RAG 检索层（{@link KbFilterProvider} 的实现）。
 *
 * <p><b>为什么放在 service 模块（2026-12-08 从 xiaozhi-server 移过来）</b>：
 * 原实现放在 {@code com.xiaozhi.knowledge}（server 模块），而 {@code DialogueApplication} 的
 * {@code @ComponentScan} 不含该包 —— 导致<b>语音链路</b>里 {@code KbFilterProvider} 取不到实例，
 * {@code RetrievalService.resolveKbIds} 返回 null，{@code buildFilter} 退化成旧口径
 * {@code user_id = 我 OR scope = 'shared'}。
 *
 * <p>两条链路口径不一致的后果：
 * <ul>
 *   <li>停用库（{@code enabled=0}）在语音链路仍会被检索到（{@code enabled} 只在 {@code selectVisible} 生效）；</li>
 *   <li>payload 里的 {@code scope}/{@code user_id} 从「冗余展示列」变成事实权限来源，写错一次即泄露；</li>
 *   <li>admin 代传进用户私有库的文档，库主在语音链路反而搜不到。</li>
 * </ul>
 *
 * <p>放到 service 模块后，server 与 dialogue 都能扫到（{@code xiaozhi-service} 在两者的
 * runtime classpath 上），两边走同一套 {@code kb_id IN (可见库)} 口径。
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
