package com.xiaozhi.config.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.config.dal.mysql.dataobject.VoiceDO;
import com.xiaozhi.config.dal.mysql.mapper.VoiceMapper;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.config.service.VoiceService;
import com.xiaozhi.role.service.RoleService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
public class VoiceServiceImpl implements VoiceService {

    /** 公共角色/公共音色的所有者，与 RoleServiceImpl、VoiceOptionAppService 同一口径 */
    private static final int ADMIN_USER_ID = 1;

    private static final String EDGE_PROVIDER = "edge";

    private static final Set<String> VOICE_TYPES = Set.of(VoiceBO.TYPE_STANDARD, VoiceBO.TYPE_CLONED);
    private static final Set<String> COST_TYPES = Set.of(VoiceBO.COST_FREE, VoiceBO.COST_PAID);
    private static final Set<String> STATES = Set.of(VoiceBO.STATE_ENABLED, VoiceBO.STATE_DISABLED);
    private static final Set<String> FLAGS = Set.of("0", "1");

    @Resource
    private VoiceMapper voiceMapper;

    @Resource
    private ConfigService configService;

    @Resource
    private RoleService roleService;

    @Override
    public List<VoiceBO> listAll() {
        return voiceMapper.selectList(new LambdaQueryWrapper<VoiceDO>()
                .orderByAsc(VoiceDO::getSort)
                .orderByAsc(VoiceDO::getVoiceId))
            .stream()
            .map(VoiceServiceImpl::toBO)
            .toList();
    }

    @Override
    public List<VoiceBO> listAvailable() {
        return voiceMapper.selectList(new LambdaQueryWrapper<VoiceDO>()
                .eq(VoiceDO::getState, VoiceBO.STATE_ENABLED)
                .orderByAsc(VoiceDO::getSort)
                .orderByAsc(VoiceDO::getVoiceId))
            .stream()
            .map(VoiceServiceImpl::toBO)
            .toList();
    }

    @Override
    public List<VoiceBO> listPrivateEnabled() {
        return voiceMapper.selectList(new LambdaQueryWrapper<VoiceDO>()
                .eq(VoiceDO::getState, VoiceBO.STATE_ENABLED)
                .eq(VoiceDO::getPrivateEnabled, "1")
                .orderByAsc(VoiceDO::getSort)
                .orderByAsc(VoiceDO::getVoiceId))
            .stream()
            .map(VoiceServiceImpl::toBO)
            .toList();
    }

    @Override
    public VoiceBO getBO(Integer voiceId) {
        if (voiceId == null) {
            return null;
        }
        VoiceDO voice = voiceMapper.selectById(voiceId);
        return voice == null ? null : toBO(voice);
    }

    @Override
    public VoiceBO findByProviderAndValue(String provider, String voiceValue) {
        if (!StringUtils.hasText(provider) || !StringUtils.hasText(voiceValue)) {
            return null;
        }
        VoiceDO voice = voiceMapper.selectOne(new LambdaQueryWrapper<VoiceDO>()
            .eq(VoiceDO::getProvider, provider.trim())
            .eq(VoiceDO::getVoiceValue, voiceValue.trim())
            .last("LIMIT 1"));
        return voice == null ? null : toBO(voice);
    }

    @Override
    public VoiceBO findByValue(String voiceValue) {
        if (!StringUtils.hasText(voiceValue)) {
            return null;
        }
        VoiceDO voice = voiceMapper.selectOne(new LambdaQueryWrapper<VoiceDO>()
            .eq(VoiceDO::getVoiceValue, voiceValue.trim())
            .orderByAsc(VoiceDO::getSort)
            .last("LIMIT 1"));
        return voice == null ? null : toBO(voice);
    }

    @Override
    public VoiceBO findPrivateDefault() {
        VoiceDO voice = voiceMapper.selectOne(new LambdaQueryWrapper<VoiceDO>()
            .eq(VoiceDO::getState, VoiceBO.STATE_ENABLED)
            .eq(VoiceDO::getPrivateDefault, "1")
            .last("LIMIT 1"));
        return voice == null ? null : toBO(voice);
    }

    @Override
    @Transactional
    public VoiceBO create(VoiceBO bo, Integer userId) {
        String provider = trim(bo.getProvider());
        String voiceValue = trim(bo.getVoiceValue());
        String label = trim(bo.getLabel());
        validateProvider(provider);
        if (findByProviderAndValue(provider, voiceValue) != null) {
            throw new IllegalArgumentException("该提供方下已存在同名音色值");
        }

        VoiceDO voice = new VoiceDO();
        voice.setProvider(provider);
        voice.setVoiceValue(voiceValue);
        voice.setLabel(label);
        voice.setLanguage(StringUtils.hasText(bo.getLanguage()) ? trim(bo.getLanguage()) : "zh-CN");
        voice.setVoiceType(normalizeEnum(bo.getVoiceType(), VOICE_TYPES, VoiceBO.TYPE_STANDARD, "音色类型"));
        voice.setCostType(normalizeEnum(bo.getCostType(), COST_TYPES, VoiceBO.COST_FREE, "计费类型"));
        voice.setState(VoiceBO.STATE_ENABLED);
        voice.setPrivateEnabled("0");
        voice.setPrivateDefault("0");
        voice.setSort(bo.getSort() != null ? bo.getSort() : nextSort());
        voice.setRemark(trimToNull(bo.getRemark()));
        voice.setCreateBy(userId);
        voice.setUpdateBy(userId);
        if (voiceMapper.insert(voice) <= 0) {
            throw new IllegalStateException("音色保存失败");
        }
        return toBO(voice);
    }

    @Override
    @Transactional
    public VoiceBO update(Integer voiceId, VoiceBO bo, Integer userId) {
        VoiceDO voice = requireExisting(voiceId);

        if (bo.getLabel() != null) {
            String label = trim(bo.getLabel());
            if (!StringUtils.hasText(label)) {
                throw new IllegalArgumentException("显示名不能为空");
            }
            voice.setLabel(label);
        }
        if (bo.getLanguage() != null) {
            String language = trim(bo.getLanguage());
            if (!StringUtils.hasText(language)) {
                throw new IllegalArgumentException("语言标签不能为空");
            }
            voice.setLanguage(language);
        }
        if (bo.getVoiceType() != null) {
            voice.setVoiceType(normalizeEnum(bo.getVoiceType(), VOICE_TYPES, VoiceBO.TYPE_STANDARD, "音色类型"));
        }
        if (bo.getCostType() != null) {
            voice.setCostType(normalizeEnum(bo.getCostType(), COST_TYPES, VoiceBO.COST_FREE, "计费类型"));
        }
        if (bo.getState() != null) {
            String state = normalizeFlag(bo.getState(), "全局状态");
            boolean isDefault = "1".equals(voice.getPrivateDefault());
            if (VoiceBO.STATE_DISABLED.equals(state) && isDefault) {
                throw new IllegalArgumentException("默认音色不能直接下架，请先把其它音色设为默认");
            }
            voice.setState(state);
            // 下架的音色不可能再对普通用户开放，避免出现 state=0 但 privateEnabled=1 的脏组合
            if (VoiceBO.STATE_DISABLED.equals(state)) {
                voice.setPrivateEnabled("0");
            }
        }
        if (bo.getPrivateEnabled() != null) {
            String enabled = bo.getPrivateEnabled() ? "1" : "0";
            if ("1".equals(enabled) && VoiceBO.STATE_DISABLED.equals(voice.getState())) {
                throw new IllegalArgumentException("音色已下架，不能开放给私人角色");
            }
            if ("0".equals(enabled) && "1".equals(voice.getPrivateDefault())) {
                throw new IllegalArgumentException("默认音色不能关闭开放，请先把其它音色设为默认");
            }
            voice.setPrivateEnabled(enabled);
        }
        if (bo.getSort() != null) {
            voice.setSort(bo.getSort());
        }
        if (bo.getRemark() != null) {
            voice.setRemark(trimToNull(bo.getRemark()));
        }
        voice.setUpdateBy(userId);
        if (voiceMapper.updateById(voice) <= 0) {
            throw new IllegalStateException("音色更新失败");
        }
        return toBO(voice);
    }

    @Override
    @Transactional
    public void delete(Integer voiceId) {
        VoiceDO voice = requireExisting(voiceId);
        if ("1".equals(voice.getPrivateDefault())) {
            throw new IllegalArgumentException("默认音色不能删除，请先把其它音色设为默认");
        }
        long used = roleService.countByVoiceName(voice.getVoiceValue());
        if (used > 0) {
            throw new IllegalArgumentException("还有 " + used + " 个角色在使用该音色，请先调整角色，或改为下架");
        }
        if (voiceMapper.deleteById(voiceId) <= 0) {
            throw new IllegalStateException("音色删除失败");
        }
    }

    @Override
    @Transactional
    public void savePolicy(List<String> enabled, String defaultVoice, Integer userId) {
        if (enabled == null || enabled.isEmpty()) {
            throw new IllegalArgumentException("至少保留一个开放音色");
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String value : enabled) {
            if (StringUtils.hasText(value)) {
                cleaned.add(value.trim());
            }
        }
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("至少保留一个开放音色");
        }
        if (!StringUtils.hasText(defaultVoice)) {
            throw new IllegalArgumentException("请指定新私人角色的默认音色");
        }
        String defaultTrimmed = defaultVoice.trim();
        if (!cleaned.contains(defaultTrimmed)) {
            throw new IllegalArgumentException("默认音色必须在开放音色集合里");
        }

        List<VoiceDO> all = voiceMapper.selectList(new LambdaQueryWrapper<VoiceDO>()
            .orderByAsc(VoiceDO::getSort)
            .orderByAsc(VoiceDO::getVoiceId));
        for (String value : cleaned) {
            VoiceDO voice = all.stream()
                .filter(item -> item.getVoiceValue().equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("音色不存在：" + value));
            if (!VoiceBO.STATE_ENABLED.equals(voice.getState())) {
                throw new IllegalArgumentException("音色已下架，不能开放：" + voice.getLabel());
            }
            validateProvider(voice.getProvider());
        }

        // 先全表清零，再写选中项：privateDefaultKey 是唯一索引，不清零会撞键
        voiceMapper.update(null, new LambdaUpdateWrapper<VoiceDO>()
            .set(VoiceDO::getPrivateEnabled, "0")
            .set(VoiceDO::getPrivateDefault, "0")
            .set(VoiceDO::getUpdateBy, userId));
        voiceMapper.update(null, new LambdaUpdateWrapper<VoiceDO>()
            .in(VoiceDO::getVoiceValue, cleaned)
            .set(VoiceDO::getPrivateEnabled, "1")
            .set(VoiceDO::getUpdateBy, userId));
        voiceMapper.update(null, new LambdaUpdateWrapper<VoiceDO>()
            .eq(VoiceDO::getVoiceValue, defaultTrimmed)
            .set(VoiceDO::getPrivateDefault, "1")
            .set(VoiceDO::getPrivateEnabled, "1")
            .set(VoiceDO::getUpdateBy, userId));
    }

    /** 提供方必须已经有一份 TTS 配置（停用的也算，允许先建音色再启用）；edge 是内置的 */
    private void validateProvider(String provider) {
        if (!StringUtils.hasText(provider)) {
            throw new IllegalArgumentException("提供方不能为空");
        }
        if (EDGE_PROVIDER.equals(provider)) {
            return;
        }
        List<ConfigBO> configs = configService.listBO(ADMIN_USER_ID, "tts", provider, null, null, null);
        if (configs == null || configs.isEmpty()) {
            throw new IllegalArgumentException("请先在语音合成配置里添加提供方：" + provider);
        }
    }

    private int nextSort() {
        VoiceDO last = voiceMapper.selectOne(new LambdaQueryWrapper<VoiceDO>()
            .orderByDesc(VoiceDO::getSort)
            .orderByDesc(VoiceDO::getVoiceId)
            .last("LIMIT 1"));
        return last == null || last.getSort() == null ? 10 : last.getSort() + 10;
    }

    private VoiceDO requireExisting(Integer voiceId) {
        VoiceDO voice = voiceId == null ? null : voiceMapper.selectById(voiceId);
        if (voice == null) {
            throw new ResourceNotFoundException("音色不存在");
        }
        return voice;
    }

    private static String normalizeEnum(String value, Set<String> allowed, String defaultValue, String fieldName) {
        if (!StringUtils.hasText(value)) {
            return defaultValue;
        }
        String normalized = value.trim();
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException(fieldName + "只能是 " + String.join(" / ", allowed));
        }
        return normalized;
    }

    private static String normalizeFlag(String value, String fieldName) {
        if (!StringUtils.hasText(value) || !FLAGS.contains(value.trim())) {
            throw new IllegalArgumentException(fieldName + "只能是 0 或 1");
        }
        return value.trim();
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private static String trimToNull(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    private static VoiceBO toBO(VoiceDO voice) {
        VoiceBO bo = new VoiceBO();
        bo.setVoiceId(voice.getVoiceId());
        bo.setProvider(voice.getProvider());
        bo.setVoiceValue(voice.getVoiceValue());
        bo.setLabel(voice.getLabel());
        bo.setLanguage(voice.getLanguage());
        bo.setVoiceType(voice.getVoiceType());
        bo.setCostType(voice.getCostType());
        bo.setState(voice.getState());
        bo.setPrivateEnabled("1".equals(voice.getPrivateEnabled()));
        bo.setPrivateDefault("1".equals(voice.getPrivateDefault()));
        bo.setSort(voice.getSort());
        bo.setRemark(voice.getRemark());
        bo.setCreateTime(voice.getCreateTime());
        bo.setUpdateTime(voice.getUpdateTime());
        return bo;
    }
}
