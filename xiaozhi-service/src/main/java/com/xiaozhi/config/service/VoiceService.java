package com.xiaozhi.config.service;

import com.xiaozhi.common.model.bo.VoiceBO;

import java.util.List;

/**
 * 音色目录（sys_voice）。
 *
 * <p>这张表只解决两件事：后台能动态新增/上下架音色，以及哪些音色对私人角色开放。
 * 角色运行时仍以 sys_role.ttsId + sys_role.voiceName 为准，不经过本服务。
 */
public interface VoiceService {

    /** 管理员列表：含已下架、含未开放，按 sort、voiceId 排序 */
    List<VoiceBO> listAll();

    /** 上架音色：管理员维护公共角色时可选；是否对普通用户开放另看 privateEnabled */
    List<VoiceBO> listAvailable();

    /** 普通用户私人角色可选：已上架且 privateEnabled=1 */
    List<VoiceBO> listPrivateEnabled();

    VoiceBO getBO(Integer voiceId);

    /** 按「提供方 + 音色值」精确查找，唯一键就是这两个字段 */
    VoiceBO findByProviderAndValue(String provider, String voiceValue);

    /** 按音色值查找；角色表只存 voiceName，校验时用它 */
    VoiceBO findByValue(String voiceValue);

    /** 当前私人角色默认音色；没有配置时返回 null */
    VoiceBO findPrivateDefault();

    /** 新增；入参由 Controller 把 *Req 转成 BO（Service 层不依赖 Req DTO） */
    VoiceBO create(VoiceBO voice, Integer userId);

    /** 编辑；只覆盖 BO 中非 null 的字段，provider/voiceValue 不可改 */
    VoiceBO update(Integer voiceId, VoiceBO voice, Integer userId);

    /**
     * 物理删除。被 sys_role.voiceName 引用的音色拒绝删除，提示改用「下架」。
     */
    void delete(Integer voiceId);

    /**
     * 保存私人角色开放策略：enabled 为开放音色值集合，defaultVoice 必须在其中。
     * 全表最多一个 privateDefault，由生成列唯一键兜底。
     */
    void savePolicy(List<String> enabled, String defaultVoice, Integer userId);
}
