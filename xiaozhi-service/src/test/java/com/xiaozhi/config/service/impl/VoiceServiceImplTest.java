package com.xiaozhi.config.service.impl;

import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.config.dal.mysql.dataobject.VoiceDO;
import com.xiaozhi.config.dal.mysql.mapper.VoiceMapper;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * sys_voice 的业务守卫：默认音色不能下架/删除、被角色引用的音色不能删除、开放策略校验。
 */
@ExtendWith(MockitoExtension.class)
class VoiceServiceImplTest {

    @Mock
    private VoiceMapper voiceMapper;

    @Mock
    private ConfigService configService;

    @Mock
    private RoleService roleService;

    private VoiceServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new VoiceServiceImpl();
        ReflectionTestUtils.setField(service, "voiceMapper", voiceMapper);
        ReflectionTestUtils.setField(service, "configService", configService);
        ReflectionTestUtils.setField(service, "roleService", roleService);
    }

    @Test
    void savePolicyRejectsEmptyEnabledList() {
        assertThatThrownBy(() -> service.savePolicy(List.of(), "zh-CN-XiaoxiaoNeural", 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("至少保留一个");
    }

    @Test
    void savePolicyRejectsDefaultOutsideEnabledList() {
        assertThatThrownBy(() -> service.savePolicy(List.of("zh-CN-YunxiNeural"), "zh-CN-XiaoxiaoNeural", 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("默认音色必须");
    }

    @Test
    void savePolicyRejectsDisabledVoice() {
        when(voiceMapper.selectList(any())).thenReturn(List.of(voice("zh-CN-XiaoxiaoNeural", "0")));

        assertThatThrownBy(() -> service.savePolicy(List.of("zh-CN-XiaoxiaoNeural"), "zh-CN-XiaoxiaoNeural", 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("已下架");
    }

    @Test
    void deleteRejectsVoiceReferencedByRoles() {
        VoiceDO voice = voice("zh-CN-XiaoxiaoNeural", "1");
        voice.setVoiceId(3);
        when(voiceMapper.selectById(3)).thenReturn(voice);
        when(roleService.countByVoiceName("zh-CN-XiaoxiaoNeural")).thenReturn(2L);

        assertThatThrownBy(() -> service.delete(3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("2 个角色");
        verify(voiceMapper, never()).deleteById(3);
    }

    @Test
    void updateRejectsDisablingDefaultVoice() {
        VoiceDO voice = voice("zh-CN-XiaoxiaoNeural", "1");
        voice.setVoiceId(3);
        voice.setPrivateDefault("1");
        when(voiceMapper.selectById(3)).thenReturn(voice);

        VoiceBO bo = new VoiceBO();
        bo.setState("0");

        assertThatThrownBy(() -> service.update(3, bo, 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("默认音色不能直接下架");
    }

    private static VoiceDO voice(String value, String state) {
        VoiceDO voice = new VoiceDO();
        voice.setVoiceValue(value);
        voice.setState(state);
        voice.setPrivateEnabled("0");
        voice.setPrivateDefault("0");
        return voice;
    }
}
