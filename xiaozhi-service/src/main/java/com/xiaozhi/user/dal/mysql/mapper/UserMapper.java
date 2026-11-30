package com.xiaozhi.user.dal.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiaozhi.user.dal.mysql.dataobject.UserDO;
import com.xiaozhi.user.model.UserProjection;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserMapper extends BaseMapper<UserDO> {

    /**
     * 锁住用户行，供「按用户串行」的配额校验使用。
     *
     * <p>只取主键，不加锁读整行，避免把密码等字段带进无谓的锁范围。
     * 必须在事务内调用，否则语句一结束锁就释放。
     */
    @Select("SELECT userId FROM sys_user WHERE userId = #{userId} FOR UPDATE")
    Integer lockById(@Param("userId") Integer userId);

    IPage<UserProjection> selectPage(Page<UserProjection> page,
                                     @Param("name") String name,
                                     @Param("email") String email,
                                     @Param("tel") String tel,
                                     @Param("isAdmin") String isAdmin,
                                     @Param("authRoleId") Integer authRoleId);
}
