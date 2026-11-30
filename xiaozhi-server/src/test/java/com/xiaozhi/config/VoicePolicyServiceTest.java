package com.xiaozhi.config;

import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.config.service.VoiceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 音色策略聚合：DB 目录为空时的兜底、开放集合与默认音色的读取、保存委托。
 */
@ExtendWith(MockitoExtension.class)
class VoicePolicyServiceTest {

    @Mock
    private VoiceService voiceService;

    private VoicePolicyService service;

    @BeforeEach
    void setUp() {
        service = new VoicePolicyService();
        ReflectionTestUtils.setField(service, "voiceService", voiceService);
    }

    @Test
    void emptyCatalogFallsBackToEdgeOnly() {
        when(voiceService.listAll()).thenReturn(List.of());

        assertThat(service.current().getPrivateEnabled())
            .containsExactlyElementsOf(VoicePolicyService.DEFAULT_ENABLED);
        assertThat(service.defaultVoice()).isEqualTo(VoicePolicyService.DEFAULT_VOICE);
    }

    @Test
    void aggregatesEnabledAndDefaultFromCatalog() {
        when(voiceService.listAll()).thenReturn(List.of(
            voice("zh-CN-XiaoxiaoNeural", "1", "1"),
            voice("zh-CN-YunxiNeural", "1", "0"),
            voice("longxiaochun_v2", "0", "0")
        ));

        VoicePolicyService.Policy policy = service.current();

        assertThat(policy.getPrivateEnabled())
            .containsExactly("zh-CN-XiaoxiaoNeural", "zh-CN-YunxiNeural");
        assertThat(policy.getPrivateDefault()).isEqualTo("zh-CN-XiaoxiaoNeural");
        assertThat(service.isEnabled("longxiaochun_v2")).isFalse();
    }

    @Test
    void fallsBackToFirstEnabledWhenDefaultIsMissing() {
        when(voiceService.listAll()).thenReturn(List.of(
            voice("zh-CN-YunxiNeural", "1", "0"),
            voice("zh-CN-XiaoyiNeural", "1", "0")
        ));

        assertThat(service.defaultVoice()).isEqualTo("zh-CN-YunxiNeural");
    }

    @Test
    void updateDelegatesValidationAndPersistenceToVoiceService() {
        when(voiceService.listAll()).thenReturn(List.of(
            voice("zh-CN-YunxiNeural", "1", "1")
        ));

        VoicePolicyService.Policy policy = service.update(
            List.of("zh-CN-YunxiNeural"), "zh-CN-YunxiNeural", 1);

        verify(voiceService).savePolicy(List.of("zh-CN-YunxiNeural"), "zh-CN-YunxiNeural", 1);
        assertThat(policy.getPrivateDefault()).isEqualTo("zh-CN-YunxiNeural");
    }

    private static VoiceBO voice(String value, String privateEnabled, String privateDefault) {
        VoiceBO voice = new VoiceBO();
        voice.setVoiceValue(value);
        voice.setState(VoiceBO.STATE_ENABLED);
        voice.setPrivateEnabled("1".equals(privateEnabled));
        voice.setPrivateDefault("1".equals(privateDefault));
        return voice;
    }
}
