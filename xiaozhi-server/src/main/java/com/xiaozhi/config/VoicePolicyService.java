package com.xiaozhi.config;

import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.config.service.VoiceService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 「私人角色可发音色」策略。
 *
 * <p>存储已经迁到 {@code sys_voice}：{@code privateEnabled} 标记开放，{@code privateDefault}
 * 配合生成列唯一键保证全表最多一个默认。本类只做聚合与兜底，CRUD 在 {@link VoiceService}。
 *
 * <p>兜底：目录为空或查询异常时回到「只开放 Edge 三个、默认晓晓」，只打 WARN，
 * 不让「我的角色」页因为音色目录问题打不开。
 */
@Slf4j
@Service
public class VoicePolicyService {

    /** 兜底开放集合：Edge 三个免费音色，不依赖任何云厂商额度 */
    static final List<String> DEFAULT_ENABLED = List.of(
        "zh-CN-XiaoxiaoNeural",
        "zh-CN-YunxiNeural",
        "zh-CN-XiaoyiNeural"
    );

    /** 兜底默认音色：晓晓 */
    static final String DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural";

    @Resource
    private VoiceService voiceService;

    /** 当前策略副本；调用方改它不会影响数据库。 */
    public Policy current() {
        List<VoiceBO> voices;
        try {
            voices = voiceService.listAll();
        } catch (RuntimeException e) {
            log.warn("音色目录读取失败，回退默认（仅 Edge 三个）: {}", e.getMessage());
            return defaults();
        }
        if (voices == null || voices.isEmpty()) {
            return defaults();
        }

        LinkedHashSet<String> enabled = new LinkedHashSet<>();
        String defaultVoice = null;
        for (VoiceBO voice : voices) {
            if (VoiceBO.STATE_ENABLED.equals(voice.getState()) && Boolean.TRUE.equals(voice.getPrivateEnabled())) {
                enabled.add(voice.getVoiceValue());
            }
            if (Boolean.TRUE.equals(voice.getPrivateDefault())) {
                defaultVoice = voice.getVoiceValue();
            }
        }
        if (enabled.isEmpty()) {
            return defaults();
        }

        Policy policy = new Policy();
        policy.setPrivateEnabled(new ArrayList<>(enabled));
        policy.setPrivateDefault(StringUtils.hasText(defaultVoice) && enabled.contains(defaultVoice)
            ? defaultVoice : enabled.iterator().next());
        return policy;
    }

    public boolean isEnabled(String voiceValue) {
        return voiceValue != null && current().getPrivateEnabled().contains(voiceValue);
    }

    public String defaultVoice() {
        return current().getPrivateDefault();
    }

    /**
     * 保存新策略。校验与落库在 {@link VoiceService#savePolicy}：
     * 至少 1 个开放、默认必须在开放集合里、不能开放已下架音色。
     * 校验失败抛 {@link IllegalArgumentException}（→ 400），旧策略保持不变。
     */
    public synchronized Policy update(List<String> privateEnabled, String privateDefault, Integer userId) {
        voiceService.savePolicy(privateEnabled, privateDefault, userId);
        return current();
    }

    private static Policy defaults() {
        Policy p = new Policy();
        p.setPrivateEnabled(new ArrayList<>(DEFAULT_ENABLED));
        p.setPrivateDefault(DEFAULT_VOICE);
        return p;
    }

    /** 聚合形状：{@code {"privateEnabled":[...],"privateDefault":"..."}} */
    public static class Policy {

        private List<String> privateEnabled = new ArrayList<>();
        private String privateDefault;

        public List<String> getPrivateEnabled() {
            return privateEnabled;
        }

        public void setPrivateEnabled(List<String> privateEnabled) {
            this.privateEnabled = privateEnabled;
        }

        public String getPrivateDefault() {
            return privateDefault;
        }

        public void setPrivateDefault(String privateDefault) {
            this.privateDefault = privateDefault;
        }
    }
}
