package com.xiaozhi.config;

import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.common.model.resp.VoiceOptionsResp;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.config.service.VoiceService;
import com.xiaozhi.role.service.RoleService;
import jakarta.annotation.Resource;
import lombok.Data;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 角色可发音色。
 *
 * <p>音色目录来自 sys_voice（不再是 jar 内的 featured.json）：管理员新增/上下架/开放后立即生效。
 * 是否可用还要看 admin 有没有启用对应 provider 的 TTS 配置；Edge 不依赖配置，恒定可用。
 * 普通用户只看到 state=1 且 privateEnabled=1 的音色。
 */
@Service
public class VoiceOptionAppService {

    /** 公共角色的所有者，与 RoleServiceImpl / UserAppService 同一口径 */
    private static final int ADMIN_USER_ID = 1;

    /** Edge 音色不由 sys_config 提供，沿用前端的 -1 约定 */
    public static final int EDGE_TTS_ID = -1;

    private static final Map<String, String> PROVIDER_LABELS = Map.of(
        "edge", "微软Edge",
        "aliyun", "阿里云"
    );

    @Resource
    private ConfigService configService;

    @Resource
    private RoleService roleService;

    @Resource
    private VoiceService voiceService;

    @Resource
    private VoicePolicyService voicePolicyService;

    /** 当前用户可见的音色；provider 没启用配置时该组整体消失 */
    public VoiceOptionsResp options() {
        List<ConfigBO> configs = configService.listBO(ADMIN_USER_ID, "tts", null, null, null, "1");
        Map<String, ConfigBO> providerConfig = pickProviderConfig(configs);
        boolean admin = isAdmin();

        // 管理员维护公共角色看全量上架音色；普通用户只看开放集合
        List<VoiceBO> visible = admin ? voiceService.listAvailable() : voiceService.listPrivateEnabled();

        Map<String, VoiceOptionsResp.VoiceGroup> groups = new LinkedHashMap<>();
        for (VoiceBO voice : visible) {
            Integer ttsId = resolveTtsId(voice.getProvider(), providerConfig);
            if (ttsId == null) {
                continue;
            }
            VoiceOptionsResp.VoiceGroup group = groups.computeIfAbsent(voice.getProvider(), provider -> {
                VoiceOptionsResp.VoiceGroup g = new VoiceOptionsResp.VoiceGroup();
                g.setProvider(provider);
                g.setProviderLabel(PROVIDER_LABELS.getOrDefault(provider, provider));
                g.setTtsId(ttsId);
                return g;
            });
            VoiceOptionsResp.VoiceItem item = new VoiceOptionsResp.VoiceItem();
            item.setValue(voice.getVoiceValue());
            item.setLabel(voice.getLabel());
            group.getVoices().add(item);
        }

        VoiceOptionsResp resp = new VoiceOptionsResp();
        resp.setGroups(new ArrayList<>(groups.values()));
        if (admin) {
            RoleBO defaultRole = roleService.getPublicDefaultBO();
            if (defaultRole != null) {
                resp.setDefaultTtsId(defaultRole.getTtsId());
                resp.setDefaultVoiceName(defaultRole.getVoiceName());
            }
        } else {
            // 普通用户的默认音色必须来自开放集合，不能继承公共默认（那可能是阿里云付费音色）
            String defaultVoice = voicePolicyService.defaultVoice();
            VoiceBO match = visible.stream()
                .filter(voice -> voice.getVoiceValue().equals(defaultVoice))
                .findFirst()
                .orElse(null);
            resp.setDefaultVoiceName(defaultVoice);
            resp.setDefaultTtsId(match == null ? null : resolveTtsId(match.getProvider(), providerConfig));
        }
        return resp;
    }

    /** 完整音色目录（含未开放的、含已下架），供后台「音色管理」表格 */
    public List<VoiceBO> catalog() {
        return voiceService.listAll();
    }

    /**
     * 校验并返回目录条目；不在清单、已下架、或所属 provider 当前不可用都会拒绝。
     * 保存角色时只认这里的返回，不接受前端直接传 ttsId。
     */
    public FeaturedVoice requireAvailableVoice(String voiceName) {
        if (voiceName == null || voiceName.isBlank()) {
            throw new IllegalArgumentException("音色值不能为空");
        }
        VoiceBO match = voiceService.findByValue(voiceName);
        if (match == null) {
            throw new IllegalArgumentException("该音色不在可选清单内");
        }
        if (!VoiceBO.STATE_ENABLED.equals(match.getState())) {
            throw new IllegalArgumentException("该音色已下架");
        }

        List<ConfigBO> configs = configService.listBO(ADMIN_USER_ID, "tts", null, null, null, "1");
        if (resolveTtsId(match.getProvider(), pickProviderConfig(configs)) == null) {
            throw new IllegalArgumentException("该音色所属的语音服务当前未启用");
        }
        return toFeatured(match);
    }

    /**
     * 私人角色专用：既要音色在目录里且 provider 可用，还要管理员已把它开放给普通用户。
     * 公共角色不走这里，管理员建公共角色仍可用全量上架目录。
     */
    public FeaturedVoice requirePrivateVoice(String voiceName) {
        if (voiceName == null || voiceName.isBlank()) {
            throw new IllegalArgumentException("音色值不能为空");
        }
        VoiceBO match = voiceService.findByValue(voiceName);
        if (match == null) {
            throw new IllegalArgumentException("该音色不在可选清单内");
        }
        if (!VoiceBO.STATE_ENABLED.equals(match.getState())) {
            throw new IllegalArgumentException("该音色已下架");
        }
        if (!Boolean.TRUE.equals(match.getPrivateEnabled())) {
            throw new IllegalArgumentException("该音色暂未开放给私人角色");
        }

        List<ConfigBO> configs = configService.listBO(ADMIN_USER_ID, "tts", null, null, null, "1");
        if (resolveTtsId(match.getProvider(), pickProviderConfig(configs)) == null) {
            throw new IllegalArgumentException("该音色所属的语音服务当前未启用");
        }
        return toFeatured(match);
    }

    /** 白名单 provider 当前实际使用的 ttsId；Edge 为 -1，provider 不可用时 null */
    public Integer ttsIdOfProvider(String provider) {
        List<ConfigBO> configs = configService.listBO(ADMIN_USER_ID, "tts", null, null, null, "1");
        return resolveTtsId(provider, pickProviderConfig(configs));
    }

    private Integer resolveTtsId(String provider, Map<String, ConfigBO> providerConfig) {
        if ("edge".equals(provider)) {
            return EDGE_TTS_ID;
        }
        ConfigBO config = providerConfig.get(provider);
        return config == null ? null : config.getConfigId();
    }

    /** 同一 provider 多份配置：默认的优先，其次 configId 最小，保证结果稳定 */
    private Map<String, ConfigBO> pickProviderConfig(List<ConfigBO> configs) {
        Map<String, ConfigBO> picked = new LinkedHashMap<>();
        configs.stream()
            .filter(config -> config.getProvider() != null)
            .sorted(Comparator
                .comparing((ConfigBO config) -> !"1".equals(config.getIsDefault()))
                .thenComparing(ConfigBO::getConfigId, Comparator.nullsLast(Integer::compareTo)))
            .forEach(config -> picked.putIfAbsent(config.getProvider(), config));
        return picked;
    }

    private static FeaturedVoice toFeatured(VoiceBO voice) {
        FeaturedVoice item = new FeaturedVoice();
        item.setProvider(voice.getProvider());
        item.setValue(voice.getVoiceValue());
        item.setLabel(voice.getLabel());
        return item;
    }

    /** 单测可覆盖；生产走 Sa-Token 角色判断 */
    boolean isAdmin() {
        return StpUtil.hasRole("admin");
    }

    /** 保留这个形状给 MyRoleAppService / 既有单测用，内部数据已经来自 sys_voice */
    @Data
    public static class FeaturedVoice {
        private String provider;
        private String value;
        private String label;
    }
}
