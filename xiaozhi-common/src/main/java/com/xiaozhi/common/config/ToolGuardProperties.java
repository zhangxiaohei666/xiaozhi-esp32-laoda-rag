package com.xiaozhi.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 工具调用护栏配置（{@code xiaozhi.tool.guard.*}）。
 *
 * <p><b>这里只有一个开关，没有配额数字。</b>配额是「工具契约」的一部分——检索类 1 次
 * 就是工具描述里写的“最多重试一次”，把它放进 yml 会出现两处真相：有人把 yml 改成 2，
 * 描述还写着 1，模型和代码说的就不是一回事；而单测断言的边界又永远等于代码里的默认值，
 * 于是“测试全绿”和“线上行为”能悄悄分叉。
 *
 * <p>所以配额与不计数名单固定在 {@code com.xiaozhi.ai.tool.ToolCallGuard} 的常量里，
 * 改它们等于改契约，必须同步改工具描述与单测。这里只留一个环境级的回滚开关：
 * {@code TOOL_GUARD_ENABLED=false} 即回到加护栏之前的行为。
 *
 * <p>将来真要做“按角色给不同额度”，那是 {@code Map<roleId, quota>} 而不是四个全局数字，
 * 到时候再加配置项，性质完全不同。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiaozhi.tool.guard")
public class ToolGuardProperties {

    /** 总开关。关掉后护栏恒放行，行为与加护栏之前完全一致。 */
    private boolean enabled = true;
}
