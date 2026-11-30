package com.xiaozhi.user.service;

import com.xiaozhi.common.model.bo.UserBO;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.user.model.UserProjection;

public interface UserService {

    PageResult<UserProjection> page(int pageNo, int pageSize, String name, String email,
                                    String tel, String isAdmin, Integer authRoleId);

    UserBO getBO(Integer userId);

    /**
     * 在事务内锁住用户行（{@code SELECT ... FOR UPDATE}），用于「按用户串行」的配额校验。
     *
     * <p>必须在已有事务里调用，否则行锁随语句结束立即释放，起不到串行作用。
     * 目前用于私人角色数量上限：先锁用户行，再 count，再插入，避免并发建出第 6 个。
     */
    void lockById(Integer userId);

    /** 管理员只有这一种定义：sys_user.isAdmin，与 userId 是几无关 */
    boolean isAdmin(Integer userId);

    UserBO getByUsername(String username);

    UserBO getByEmail(String email);

    UserBO getByTel(String tel);

    UserBO create(UserBO user);

    /**
     * 局部更新：user 里为 null 的字段保持库里原值。
     *
     * @return 落库后的完整用户信息，调用方不必再查一遍
     */
    UserBO update(UserBO user);

    /** 登录成功后记下时间与来源 IP。只写这两列：拿登录时读到的整份资料回写，会盖掉同一时刻管理端做的禁用、改密 */
    void recordLogin(Integer userId, String loginIp);

    /** 账号 state 为禁用时抛 UnauthorizedException，user 为 null 时不判断。 */
    void requireEnabled(UserBO user);
}
