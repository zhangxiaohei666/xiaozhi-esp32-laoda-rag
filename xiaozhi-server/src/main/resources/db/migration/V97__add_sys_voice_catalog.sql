-- 音色目录：把原先写死在 voices/featured.json 里的 10 个音色搬进数据库。
-- 运行时不查这张表：角色仍以 sys_role.ttsId + sys_role.voiceName 为准，
-- 这张表只负责「后台能新增音色」和「哪些音色对私人角色开放」。
-- state：全局上下架（0 下架，管理员列表仍可见，可恢复）
-- privateEnabled：是否开放给普通用户的私人角色（与 state 独立）
-- privateDefault：新私人角色的默认音色；privateDefaultKey 生成列保证全表最多一个 "1"

CREATE TABLE IF NOT EXISTS `sys_voice` (
    `voiceId`           INT          NOT NULL AUTO_INCREMENT COMMENT '音色ID',
    `provider`          VARCHAR(32)  NOT NULL COMMENT '提供方：edge/aliyun/...，与 sys_config.provider 对齐',
    `voiceValue`        VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '音色值，区分大小写',
    `label`             VARCHAR(64)  NOT NULL COMMENT '后台与用户端显示名',
    `language`          VARCHAR(32)  NOT NULL DEFAULT 'zh-CN' COMMENT '语言标签',
    `voiceType`         VARCHAR(16)  NOT NULL DEFAULT 'standard' COMMENT 'standard-标准音色，cloned-复刻音色',
    `costType`          VARCHAR(16)  NOT NULL DEFAULT 'free' COMMENT 'free-免费，paid-付费',
    `state`             CHAR(1)      NOT NULL DEFAULT '1' COMMENT '全局状态：1-上架，0-下架',
    `privateEnabled`    CHAR(1)      NOT NULL DEFAULT '0' COMMENT '是否开放给私人角色：1-是，0-否',
    `privateDefault`    CHAR(1)      NOT NULL DEFAULT '0' COMMENT '是否私人角色默认音色：1-是，0-否',
    `privateDefaultKey` TINYINT GENERATED ALWAYS AS (IF(`privateDefault` = '1', 1, NULL)) STORED COMMENT '默认音色唯一约束辅助列',
    `sort`              INT          NOT NULL DEFAULT 100 COMMENT '展示排序，越小越靠前',
    `remark`            VARCHAR(255) DEFAULT NULL COMMENT '备注',
    `createBy`          INT          DEFAULT NULL COMMENT '创建人用户ID',
    `createTime`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updateBy`          INT          DEFAULT NULL COMMENT '最后修改人用户ID',
    `updateTime`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`voiceId`),
    UNIQUE KEY `uk_voice_provider_value` (`provider`, `voiceValue`),
    UNIQUE KEY `uk_voice_private_default` (`privateDefaultKey`),
    KEY `idx_voice_private` (`state`, `privateEnabled`, `sort`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '音色目录与私人角色开放策略';

-- 初始 10 个音色：Edge 3 个免费音色开放给私人角色，默认晓晓；阿里云 7 个暂不开放。
INSERT IGNORE INTO `sys_voice`
    (`provider`, `voiceValue`, `label`, `language`, `voiceType`, `costType`,
     `state`, `privateEnabled`, `privateDefault`, `sort`, `remark`, `createBy`, `updateBy`)
VALUES
    ('aliyun', 'cosyvoice-v2:cosyvoice-v2-laoda-d21bc5a42cce4691b6dd81ecd6f74379', '牢大', 'zh-CN', 'cloned', 'paid', '1', '0', '0', 10, '阿里云复刻音色', 1, 1),
    ('aliyun', 'cosyvoice-v3-flash:cosyvoice-v3-flash-xfv3f-eff35149e707414b9b0d360051a55471', '雪峰', 'zh-CN', 'cloned', 'paid', '1', '0', '0', 20, '阿里云复刻音色', 1, 1),
    ('edge', 'zh-CN-XiaoxiaoNeural', '晓晓', 'zh-CN', 'standard', 'free', '1', '1', '1', 30, 'Edge 免费音色，私人角色默认', 1, 1),
    ('edge', 'zh-CN-YunxiNeural', '云希', 'zh-CN', 'standard', 'free', '1', '1', '0', 40, 'Edge 免费音色', 1, 1),
    ('edge', 'zh-CN-XiaoyiNeural', '晓伊', 'zh-CN', 'standard', 'free', '1', '1', '0', 50, 'Edge 免费音色', 1, 1),
    ('aliyun', 'longxiaochun_v2', '龙小淳', 'zh-CN', 'standard', 'paid', '1', '0', '0', 60, '阿里云标准音色', 1, 1),
    ('aliyun', 'longxiu_v2', '龙修', 'zh-CN', 'standard', 'paid', '1', '0', '0', 70, '阿里云标准音色', 1, 1),
    ('aliyun', 'qwen3-tts-instruct-flash-realtime:Cherry', 'Cherry', 'zh-CN', 'standard', 'paid', '1', '0', '0', 80, '千问实时语音音色', 1, 1),
    ('aliyun', 'qwen3-tts-flash-realtime:Ethan', 'Ethan', 'zh-CN', 'standard', 'paid', '1', '0', '0', 90, '千问实时语音音色', 1, 1),
    ('aliyun', 'qwen3-tts-instruct-flash-realtime:Serena', 'Serena', 'zh-CN', 'standard', 'paid', '1', '0', '0', 100, '千问实时语音音色', 1, 1);
