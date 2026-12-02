package com.xiaozhi.knowledge.service;

import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.exception.UnauthorizedException;
import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.common.model.bo.KnowledgeDocBO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 知识库的数据级鉴权，**与业务逻辑解耦**：Controller / Service 只调用本类的方法下判断，
 * 不再各自散落写 if-else。
 *
 * <p>职责边界（三层里的第三层）：
 * <ul>
 *   <li>第 1 层「登录」由 Sa-Token 拦截器统一做（{@code StpUtil.checkLogin()}）</li>
 *   <li>第 2 层「能不能用这个功能」由接口上的 {@code @SaCheckPermission} 做</li>
 *   <li><b>第 3 层「能看/改哪几条数据」就是本类</b></li>
 * </ul>
 *
 * <p><b>管理员从不硬编码 userId</b>：走 Sa-Token 的 {@code StpUtil.hasRole("admin")}，
 * 而角色由 {@code StpInterfaceImpl} 从 {@code sys_user.isAdmin} + {@code sys_auth_role.roleKey}
 * 实时计算。以后新增管理员只需改一条数据（{@code UPDATE sys_user SET isAdmin='1' ...}），代码零改动。
 */
@Slf4j
@Component
public class KnowledgeAccessGuard {

    /** Sa-Token 里超级管理员的角色 key（{@code StpInterfaceImpl.ADMIN_ROLE_KEY}） */
    public static final String ADMIN_ROLE_KEY = "admin";

    /**
     * 库表读取入口。
     *
     * <p><b>为什么 Guard 依赖 Service</b>：文档的可见性从 2026-12-01 起由"所属库"决定，
     * 不再看 {@code doc.scope}（那是冗余展示列）。判权限必须读到库，
     * 而 {@code KnowledgeBaseService} 不反过来依赖 Guard，是单向的，不会循环。
     */
    @Resource
    private KnowledgeBaseService knowledgeBaseService;

    /** 当前登录用户 id。**身份只从会话取，绝不接受前端传参**，否则可伪造。 */
    public Integer currentUserId() {
        return StpUtil.getLoginIdAsInt();
    }

    /** 当前登录用户是不是管理员。 */
    public boolean isAdmin() {
        return StpUtil.hasRole(ADMIN_ROLE_KEY);
    }

    /**
     * 创建文档时校验可见性：只有管理员能把资料设为共享。
     *
     * <p>普通用户一旦能把私人文件设成 shared，等于自己把资料公开给所有人，属于越权，必须拦。
     */
    public void assertCanCreateScope(String scope) {
        if (!KnowledgeDocBO.SCOPE_PRIVATE.equalsIgnoreCase(scope) && !isAdmin()) {
            throw new UnauthorizedException("只有管理员可以把资料设为共享");
        }
    }

    /**
     * 往某个库写资料（上传 / 重建）：库必须存在且启用；普通用户只能写自己的私有库。
     *
     * <p><b>这一条堵的是改造中最危险的那个洞</b>：上传接口一旦接收 {@code kbId}，
     * 若沿用老的 {@code assertCanCreateScope(scope)}（只看请求里的 scope 字段），
     * 普通用户把 kbId 指向公共库、scope 传 private，就能把文件塞进公共库。
     * 现在 scope 不再由请求决定，而是由库决定，所以判断也必须落在库上。
     *
     * @throws ResourceNotFoundException 库不存在
     * @throws OperationFailedException  库已停用
     * @throws UnauthorizedException     普通用户写公共库，或写别人的私有库
     */
    public void assertCanWriteKb(KnowledgeBaseBO kb, Integer userId) {
        if (kb == null) {
            throw new ResourceNotFoundException("知识库不存在");
        }
        if (!kb.active()) {
            throw new OperationFailedException("知识库已停用：" + kb.getName());
        }
        if (isAdmin()) {
            return;
        }
        if (kb.sharedScope()) {
            throw new UnauthorizedException("只有管理员可以往公共库上传资料");
        }
        if (userId == null || !userId.equals(kb.getOwnerId())) {
            throw new UnauthorizedException("只能往自己的知识库上传资料");
        }
    }

    /**
     * 建库前的数量约束：<b>一个 owner 一个私有库</b>（2026-12-03）。
     *
     * <p>为什么要这条：库是权限容器，不是分类目录。分类靠文档上的 {@code category}，
     * 不靠多建库。放开让用户建无限个私有库，结果是每个库里各有一份分类，
     * 检索要跨库拼、列表要跨库读，复杂度全上来了，而用户并没有因此得到新能力。
     *
     * <p>管理员不受限：他要维护公共库，将来也可能需要按业务分多个公共库。
     *
     * <p>落点在 Guard 而不是 Controller —— 与其余四条 assert 保持同一个判断入口，
     * 以后要改数量策略（比如放宽到 3 个）只改这一个方法。
     *
     * @param ownerId 库的归属人（私有库=当前用户；公共库传 0）
     * @param scope   shared / private
     * @throws UnauthorizedException 普通用户已有一个私有库
     */
    public void assertCanAddBase(Integer ownerId, String scope) {
        if (isAdmin()) {
            return;
        }
        // 公共库本来就只有管理员能建，走到这里说明是私有库
        if (!KnowledgeDocBO.SCOPE_PRIVATE.equalsIgnoreCase(scope)) {
            return;
        }
        if (ownerId == null) {
            throw new UnauthorizedException("匿名用户不能建库");
        }
        if (!knowledgeBaseService.privateKbIdsOf(ownerId).isEmpty()) {
            throw new OperationFailedException(
                    "每人只能有一个私有知识库，你已经有「我的私人资料」了");
        }
    }

    /**
     * 能不能看某个库。公共库所有人可见，私有库仅库主，管理员全部可见。
     *
     * <p>无权时抛 404 而不是「无权」，不暴露这个库存在。
     *
     * <p><b>管理员分支（2026-12-03 补）</b>：此前这里没有 isAdmin 判断，
     * 管理员点开别人的私有库会抛 404，而 {@link #assertCanManageKb} 对管理员直接放行 ——
     * 「能管却不能看」自相矛盾。管理员的职责是管理用户资料，看不到就无法管理，故对齐放开。
     */
    public void assertCanSeeKb(KnowledgeBaseBO kb, Integer userId) {
        if (kb == null) {
            throw new ResourceNotFoundException("知识库不存在");
        }
        if (isAdmin()) {
            return;
        }
        if (kb.sharedScope()) {
            return;
        }
        if (userId != null && userId.equals(kb.getOwnerId())) {
            return;
        }
        throw new ResourceNotFoundException("知识库不存在");
    }

    /**
     * 管理某个库（改名 / 改切法 / 停用 / 删除）：库主或管理员。
     *
     * <p>与 {@link #assertCanWriteKb} 的差别：那个是"往里写资料"，这个是"改库本身"。
     * 普通用户对自己的私有库两样都有；对公共库两样都没有。
     */
    public void assertCanManageKb(KnowledgeBaseBO kb, Integer userId) {
        if (kb == null) {
            throw new ResourceNotFoundException("知识库不存在");
        }
        if (isAdmin()) {
            return;
        }
        if (kb.sharedScope()) {
            throw new UnauthorizedException("公共库只有管理员可以修改");
        }
        if (userId == null || !userId.equals(kb.getOwnerId())) {
            throw new UnauthorizedException("只能管理自己的知识库");
        }
    }

    /**
     * 取文档所属的库。文档的 {@code kbId} 为空（理论上不会）或库被删时返回 null。
     *
     * <p>每次判权限都查一次库：73 篇的规模下这点开销可以忽略，
     * 换来的是「改库的 scope 后立刻生效」，不用刷新文档上的冗余列。
     */
    public KnowledgeBaseBO kbOf(KnowledgeDocBO doc) {
        if (doc == null || doc.getKbId() == null) {
            return null;
        }
        return knowledgeBaseService.get(doc.getKbId());
    }

    /**
     * 查看某份文档：它所在的库我能看，才允许。
     *
     * <p>2026-12-01 改动：以前看 {@code doc.scope}，现在看库 —— 文档上的 scope
     * 已降级为冗余展示列，改库可见性时不会同步刷 73 行文档。
     */
    public void assertCanSee(KnowledgeDocBO doc, Integer userId) {
        if (doc == null) {
            throw new ResourceNotFoundException("文档不存在");
        }
        assertCanSeeKb(kbOf(doc), userId);
    }

    /**
     * 删除 / 重试 / 改归属等写操作：本人上传的、本人库里的（含别人代传进我的库的），或管理员。
     *
     * <p>2026-12-01 加的"本人库里"这条：库主把文件传进自己的库之后，
     * {@code userId} 记的是当初上传的人；若只认同一个人，库主反而删不掉自己库里的东西。
     */
    public void assertCanModify(KnowledgeDocBO doc, Integer userId) {
        if (doc == null) {
            throw new ResourceNotFoundException("文档不存在");
        }
        if (isAdmin()) {
            return;
        }
        if (userId != null && userId.equals(doc.getUserId())) {
            return;
        }
        KnowledgeBaseBO kb = kbOf(doc);
        if (kb != null && !kb.sharedScope() && userId != null && userId.equals(kb.getOwnerId())) {
            return;
        }
        throw new UnauthorizedException("只能操作自己上传的资料");
    }

    /**
     * 列表查询的过滤条件构造：非管理员只能看「自己的 + 共享的」，管理员不限。
     *
     * @return true 表示需要按 userId/scope 过滤；false 表示可看全部
     */
    public boolean needOwnerFilter() {
        return !isAdmin();
    }
}