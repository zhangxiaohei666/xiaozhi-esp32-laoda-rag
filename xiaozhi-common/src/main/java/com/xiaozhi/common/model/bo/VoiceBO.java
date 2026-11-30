package com.xiaozhi.common.model.bo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 音色目录项（sys_voice）。
 *
 * <p>只用于「后台管理音色」和「普通用户可发音色」两件事；
 * 角色真正用哪个音色仍看 sys_role.ttsId + sys_role.voiceName，运行时不回查本对象。
 */
@Data
public class VoiceBO {

    public static final String STATE_ENABLED = "1";
    public static final String STATE_DISABLED = "0";

    public static final String TYPE_STANDARD = "standard";
    public static final String TYPE_CLONED = "cloned";

    public static final String COST_FREE = "free";
    public static final String COST_PAID = "paid";

    private Integer voiceId;
    private String provider;
    private String voiceValue;
    private String label;
    private String language;
    private String voiceType;
    private String costType;
    private String state;
    private Boolean privateEnabled;
    private Boolean privateDefault;
    private Integer sort;
    private String remark;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
