package com.xiaozhi.knowledge.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.model.bo.KnowledgeBaseBO;
import com.xiaozhi.knowledge.convert.KnowledgeConvert;
import com.xiaozhi.knowledge.dal.mysql.dataobject.KnowledgeBaseDO;
import com.xiaozhi.knowledge.dal.mysql.dataobject.KnowledgeDocDO;
import com.xiaozhi.knowledge.dal.mysql.mapper.KnowledgeBaseMapper;
import com.xiaozhi.knowledge.dal.mysql.mapper.KnowledgeDocMapper;
import com.xiaozhi.knowledge.service.KnowledgeBaseService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 知识库表的 MySQL 实现。
 *
 * <p><b>可见性只有三档</b>（见方案 §六）：公共库所有人、私有库仅库主、其余看不到。
 * 这里没有成员表，所以 {@link #listVisible} 的判定就是"shared 或 ownerId=我"。
 *
 * <p><b>为什么 {@code visibleKbIds} 可能为空</b>：普通用户既没有私有库、
 * 系统里又没有任何公共库时，列表就是空。调用方必须当"查不到"处理，
 * 不能把空 {@code IN} 当成不过滤。
 */
@Slf4j
@Service
public class KnowledgeBaseServiceImpl implements KnowledgeBaseService {

    /** 普通用户默认私有库的名字。改这个名字会让老用户的自动建库路径走到新库，别乱改。 */
    private static final String PRIVATE_KB_NAME = "我的私人资料";

    @Resource
    private KnowledgeBaseMapper baseMapper;

    @Resource
    private KnowledgeDocMapper docMapper;

    @Resource
    private KnowledgeConvert knowledgeConvert;

    @Override
    public KnowledgeBaseBO get(Long id) {
        if (id == null) {
            return null;
        }
        KnowledgeBaseDO row = baseMapper.selectById(id);
        return row == null ? null : knowledgeConvert.toBO(row);
    }

    @Override
    public KnowledgeBaseBO getDefault() {
        return get(KnowledgeBaseBO.DEFAULT_ID);
    }

    @Override
    public KnowledgeBaseBO getOrCreatePrivate(Integer ownerId) {
        if (ownerId == null) {
            throw new IllegalArgumentException("匿名用户不能拥有私有库");
        }
        KnowledgeBaseBO existing = findFirstPrivate(ownerId);
        if (existing != null) {
            return existing;
        }
        KnowledgeBaseBO bo = new KnowledgeBaseBO();
        bo.setName(PRIVATE_KB_NAME);
        bo.setScope(KnowledgeBaseBO.SCOPE_PRIVATE);
        bo.setOwnerId(ownerId);
        bo.setDescription("个人资料默认落点（系统自动创建）");
        try {
            insert(bo);
            log.info("为普通用户自动建私有库: ownerId={}, kbId={}", ownerId, bo.getId());
            return bo;
        } catch (DuplicateKeyException e) {
            // 并发首次上传：另一请求刚建好同名库，重查即可
            KnowledgeBaseBO again = findFirstPrivate(ownerId);
            if (again == null) {
                throw new OperationFailedException("创建私有库时发生并发冲突且无法定位，请重试", e);
            }
            return again;
        }
    }

    /** 该用户名下 id 最小的私有库（"默认私有库"的判定口径）。 */
    private KnowledgeBaseBO findFirstPrivate(Integer ownerId) {
        List<KnowledgeBaseDO> rows = baseMapper.selectList(new LambdaQueryWrapper<KnowledgeBaseDO>()
                .eq(KnowledgeBaseDO::getOwnerId, ownerId)
                .eq(KnowledgeBaseDO::getScope, KnowledgeBaseDO.SCOPE_PRIVATE)
                .orderByAsc(KnowledgeBaseDO::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : knowledgeConvert.toBO(rows.get(0));
    }

    @Override
    public List<KnowledgeBaseBO> listVisible(Integer userId, boolean admin) {
        return selectVisible(userId, admin, false);
    }

    @Override
    public List<Long> visibleKbIds(Integer userId, boolean admin) {
        // 检索口径：只含启用库。停用库的资料不能被搜出来
        return selectVisible(userId, admin, true).stream().map(KnowledgeBaseBO::getId).toList();
    }

    @Override
    public List<Long> visibleKbIdsIncludeDisabled(Integer userId, boolean admin) {
        // 账本口径：含停用库。资料还在，只是不参与检索
        return selectVisible(userId, admin, false).stream().map(KnowledgeBaseBO::getId).toList();
    }

    /**
     * 「我能看到的库」的公共查询。
     *
     * @param onlyEnabled true = 检索口径（剔除停用库）；false = 账本口径（含停用库）
     */
    private List<KnowledgeBaseBO> selectVisible(Integer userId, boolean admin, boolean onlyEnabled) {
        LambdaQueryWrapper<KnowledgeBaseDO> w = new LambdaQueryWrapper<>();
        if (onlyEnabled) {
            w.eq(KnowledgeBaseDO::getEnabled, KnowledgeBaseDO.ENABLED_YES);
        }
        if (!admin) {
            // (scope='shared' OR ownerId=我)
            // userId 为空时不拼 ownerId 条件，退化成"只看公共库"（fail-closed）
            w.and(q -> {
                q.eq(KnowledgeBaseDO::getScope, KnowledgeBaseDO.SCOPE_SHARED);
                if (userId != null) {
                    q.or().eq(KnowledgeBaseDO::getOwnerId, userId);
                }
            });
        }
        w.orderByAsc(KnowledgeBaseDO::getId);
        return baseMapper.selectList(w).stream().map(knowledgeConvert::toBO).toList();
    }

    @Override
    public List<Long> privateKbIdsOf(Integer ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        // 故意不加 enabled 条件：停用的私有库仍占配额，否则"停用再建库"可绕过上传上限
        return baseMapper.selectList(new LambdaQueryWrapper<KnowledgeBaseDO>()
                        .select(KnowledgeBaseDO::getId)
                        .eq(KnowledgeBaseDO::getOwnerId, ownerId)
                        .eq(KnowledgeBaseDO::getScope, KnowledgeBaseDO.SCOPE_PRIVATE))
                .stream().map(KnowledgeBaseDO::getId).toList();
    }

    @Override
    public void insert(KnowledgeBaseBO bo) {
        if (bo == null) {
            throw new IllegalArgumentException("建库需要参数");
        }
        KnowledgeBaseDO row = knowledgeConvert.toDO(bo);
        // 默认值：让调用方只填名字也能建出一个可用的私有库
        if (row.getScope() == null) {
            row.setScope(KnowledgeBaseDO.SCOPE_PRIVATE);
        }
        if (row.getOwnerId() == null) {
            row.setOwnerId(KnowledgeBaseDO.OWNER_PUBLIC);
        }
        if (row.getChunkMethod() == null) {
            row.setChunkMethod(KnowledgeBaseDO.METHOD_AUTO);
        }
        if (row.getChunkTokenNum() == null) {
            row.setChunkTokenNum(512);
        }
        if (row.getChunkOverlap() == null) {
            row.setChunkOverlap(100);
        }
        if (row.getEnabled() == null) {
            row.setEnabled(KnowledgeBaseDO.ENABLED_YES);
        }
        if (row.getDescription() == null) {
            row.setDescription("");
        }
        baseMapper.insert(row);
        bo.setId(row.getId());
        log.info("建库: id={}, name={}, scope={}, ownerId={}, method={}",
                row.getId(), row.getName(), row.getScope(), row.getOwnerId(), row.getChunkMethod());
    }

    @Override
    public void update(KnowledgeBaseBO bo) {
        if (bo == null || bo.getId() == null) {
            throw new IllegalArgumentException("更新库需要 id");
        }
        // 只挑可改字段：scope 与 ownerId 故意不取，改可见性/归属必须走专用接口
        KnowledgeBaseDO row = new KnowledgeBaseDO();
        row.setId(bo.getId());
        row.setName(bo.getName());
        row.setDescription(bo.getDescription());
        row.setChunkMethod(bo.getChunkMethod());
        row.setChunkTokenNum(bo.getChunkTokenNum());
        row.setChunkOverlap(bo.getChunkOverlap());
        row.setEnabled(bo.getEnabled());
        // updateById 只更新非 null 字段，没传的保持原值
        baseMapper.updateById(row);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("删库需要 id");
        }
        if (id == KnowledgeBaseBO.DEFAULT_ID) {
            throw new OperationFailedException("默认库不能删除：存量资料都挂在它下面");
        }
        long docs = countDocs(id);
        if (docs > 0) {
            throw new OperationFailedException(
                    "库里还有 " + docs + " 篇文档，先清空再删（不做级联删除，避免四处只清一半）");
        }
        baseMapper.deleteById(id);
        log.info("删库: id={}", id);
    }

    @Override
    public long countDocs(Long kbId) {
        if (kbId == null) {
            return 0L;
        }
        Long n = docMapper.selectCount(
                new LambdaQueryWrapper<KnowledgeDocDO>().eq(KnowledgeDocDO::getKbId, kbId));
        return n == null ? 0L : n;
    }

    @Override
    public KnowledgeBaseBO assertEnabled(Long kbId) {
        KnowledgeBaseBO kb = get(kbId);
        if (kb == null) {
            throw new ResourceNotFoundException("知识库不存在: " + kbId);
        }
        if (!kb.active()) {
            throw new OperationFailedException("知识库已停用: " + kb.getName());
        }
        return kb;
    }
}
