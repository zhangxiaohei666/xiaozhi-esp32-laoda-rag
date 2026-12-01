package com.xiaozhi.knowledge.dal.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xiaozhi.knowledge.dal.mysql.dataobject.KnowledgeBaseDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * 知识库表 Mapper。
 *
 * <p>条件都很简单（按 id、按 scope+ownerId），用 {@code LambdaQueryWrapper} 在 Service 里拼即可，
 * 不建 XML —— 与 {@link KnowledgeDocMapper} 同一套做法。
 */
@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseDO> {
}
