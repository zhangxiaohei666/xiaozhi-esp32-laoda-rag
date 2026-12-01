-- ============================================================================
-- 知识库（分组）表 + 文档表/块表挂库号
--
-- 目的：把一个"全局一套切块参数 + scope 二值可见性"的模型，改成
--       "用户 → 库 → 文档 → 块"四级，切法与可见性都由库承载。
--
-- 存量处置：73 篇全部落到默认库 id=1（校园公共资料），
--           块与检索行为与改造前完全一致（chunkMethod=AUTO 就是老的 classify）。
--
-- 执行前必读：
--   1. 必须先停服。老代码按 uk_owner_hash(userId, contentHash) 查重，
--      索引换成 uk_kb_hash(kbId, contentHash) 之后老代码"查不到但插得进"，
--      会产生重复文档。必须代码与本节同时上线。
--   2. 先查重：SELECT kbId, contentHash, COUNT(*) FROM sys_knowledge_doc
--              GROUP BY kbId, contentHash HAVING COUNT(*)>1;
--      现在全是 kbId=1，同一用户同一内容本就唯一，结果应为空。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1. 知识库表
-- ---------------------------------------------------------------------------
CREATE TABLE sys_knowledge_base
(
    id            BIGINT UNSIGNED  NOT NULL AUTO_INCREMENT
        COMMENT '主键',
    name          VARCHAR(128)     NOT NULL
        COMMENT '库名，同一归属下不可重名',
    scope         VARCHAR(16)      NOT NULL DEFAULT 'private'
        COMMENT '可见性：shared-所有人 private-仅本人（与 sys_knowledge_doc.scope 同值域）',
    ownerId       INT UNSIGNED     NOT NULL DEFAULT 0
        COMMENT '归属人；公共库固定为 0',
    chunkMethod   VARCHAR(16)      NOT NULL DEFAULT 'AUTO'
        COMMENT '切法：AUTO/TABLE/LAW/QA/ONE/GENERAL/NAIVE。AUTO=沿用老 classify，保证存量块不变',
    chunkTokenNum INT UNSIGNED     NOT NULL DEFAULT 512
        COMMENT '块目标 token。注意：AUTO 忽略此列，仍用 KnowledgeChunker.CHUNK_TOKEN_NUM=512 与 STRETCH=4/3',
    chunkOverlap  INT UNSIGNED     NOT NULL DEFAULT 100
        COMMENT '相邻块重叠字符数（非 token）。实际生效值还会被 MIN_ADVANCE_CHARS 压',
    description   VARCHAR(512)     NOT NULL DEFAULT ''
        COMMENT '说明',
    enabled       TINYINT UNSIGNED NOT NULL DEFAULT 1
        COMMENT '1-启用 0-停用。停用的库，检索时不下发、列表里可见',
    createTime    DATETIME         DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updateTime    DATETIME         DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',

    PRIMARY KEY (id),
    -- 同一归属下库名唯一；不同用户可以有同名库
    UNIQUE KEY uk_owner_name (ownerId, name),
    KEY idx_scope (scope)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT ='知识库（分组）表';

-- ---------------------------------------------------------------------------
-- 2. 两个初始库
--
--    ⚠️ 为什么必须有 2 号库（很容易漏）：
--       存量 73 篇里 4 篇是 scope=private（doc 76~79）。若把它们的 kbId 也填 1，
--       它们就挂进了公共库，检索时**所有用户都能查到这 4 篇私人资料** —— 直接泄露。
--       所以先建一个 private 库接住它们，下面第 3 步再按 scope 分流。
--
--    ownerId=1 是本环境的管理员 admin（也是这 4 篇的上传人，与 sys_knowledge_doc.userId 一致）。
--    换环境部署时要把这个 1 改成实际的私人资料归属人 id。
-- ---------------------------------------------------------------------------
INSERT INTO sys_knowledge_base (id, name, scope, ownerId, chunkMethod, description)
VALUES (1, '校园公共资料', 'shared', 0, 'AUTO',
        '默认库，存量公共资料迁入；AUTO 沿用现有自动判类型，保证块数不变'),
       (2, '我的私人资料', 'private', 1, 'AUTO',
        '存量 4 篇私人资料（doc 76~79）迁入；仅归属人可见');

-- ---------------------------------------------------------------------------
-- 3. 文档表挂库号
--    DEFAULT 1 先把 73 行整体填成公共库，再按 scope 把私人资料拨到 2 号库。
--    分两步而不是一条 UPDATE 的原因：要让"新增列的默认值"这件事显式写出来，
--    以后有人看这条迁移，能一眼知道"默认落公共库"是有意的、并且被下一句纠正过。
-- ---------------------------------------------------------------------------
ALTER TABLE sys_knowledge_doc
    ADD COLUMN kbId BIGINT UNSIGNED NOT NULL DEFAULT 1
        COMMENT '所属知识库（= sys_knowledge_base.id）' AFTER id;

UPDATE sys_knowledge_doc SET kbId = 2 WHERE scope = 'private';

-- ---------------------------------------------------------------------------
-- 4. 去重维度：人 + 内容  →  库 + 内容
--
--    旧键 uk_owner_hash(userId, contentHash) 意味着"同一用户同一内容只能有一条"，
--    加了库之后，同一份文件放进两个库必须是两条，旧键会直接挡死。
--
--    新键还有一个副产品：公共库里两个用户传同一份文件，只会有一条（旧模型是两条），
--    这正是"公共库不该有重复"想要的效果。
-- ---------------------------------------------------------------------------
ALTER TABLE sys_knowledge_doc
    DROP INDEX uk_owner_hash,
    ADD UNIQUE KEY uk_kb_hash (kbId, contentHash);

CREATE INDEX idx_doc_kb ON sys_knowledge_doc (kbId);

-- ---------------------------------------------------------------------------
-- 5. 块表冗余库号：过滤时不必先查文档再反推库
--
--    同样要按文档的 scope 分流，否则 4 篇私人资料的 9 个块会被当成公共块，
--    检索时即使文档层过滤对了，块层仍可能被别的路径捞出来。
-- ---------------------------------------------------------------------------
ALTER TABLE sys_knowledge_chunk
    ADD COLUMN kbId BIGINT UNSIGNED NOT NULL DEFAULT 1
        COMMENT '所属知识库（冗余，免二次查文档）' AFTER docId;

UPDATE sys_knowledge_chunk SET kbId = 2 WHERE docId IN (76, 77, 78, 79);

CREATE INDEX idx_chunk_kb ON sys_knowledge_chunk (kbId);
