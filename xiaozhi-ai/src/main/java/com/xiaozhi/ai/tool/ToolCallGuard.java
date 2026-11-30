package com.xiaozhi.ai.tool;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.xiaozhi.common.config.ToolGuardProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 工具调用护栏：限制同一工具在同一轮里的调用次数与重复调用。
 *
 * <p><b>为什么放在执行器外面而不是工具里</b>：二十多个工具各写一份计数是灾难，
 * 且新加工具必然漏。放在 {@link XiaoZhiToolCallingManager} 的统一入口，一次生效。
 *
 * <p><b>它管什么</b>：同一个工具本轮调了几次、参数是不是和上一次一模一样。
 * <b>它不管什么</b>：该不该调用（模型的判断）、能不能调用（权限与业务校验）。
 *
 * <p><b>语义前提不是它的事</b>：例如深度检索要求“先调过普通检索且分数低于 0.60”，
 * 那是工具自己的四条件门，自己从本轮报文里读，<b>不读这里的计数器</b>。
 *
 * <p>轮次键直接复用 {@link ToolCallActivityRegistry#keyOf(Map)}：它缺 owner 或轮次号时返回 null，
 * 这里就放行——护栏是成本护栏，不是安全护栏，放行不会造成越权。
 */
@Slf4j
@Component
public class ToolCallGuard {

    /** 与 ToolCallActivityRegistry 同口径：轮次过完就没人查了 */
    private static final Duration RETENTION = Duration.ofMinutes(30);

    // ── 配额：属于工具契约的一部分，固定在这里，不放 yml ────────────────────────
    // 为什么不做成配置项：这四个数字和工具描述是同一件事（检索 1 次 = 描述里的
    // “两次落空即声明资料暂缺”）。放进 yml 会出现两处真相，而且单测断言的是这里
    // 的默认值，yml 一改，测试仍全绿、线上已经换了规则。
    // 改这里的任何数字，必须同步改对应工具描述与 ToolCallGuardTest。

    /** 检索类：不满意换另一个工具，不允许原地重试 */
    private static final int SEARCH_QUOTA = 1;

    /** 普通查询类："A 区呢""B 区呢" 是合法追问，给 1 会误杀 */
    private static final int QUERY_QUOTA = 3;

    /** prepare 类：不落库但会真调学校接口；模型顺序试三个时段正常，第 4 次才是绕圈 */
    private static final int PREPARE_QUOTA = 3;

    /** 控制类：换角色、退会话、新会话，一轮一次 */
    private static final int CONTROL_QUOTA = 1;

    /** 检索类工具：不满意换另一个，不允许原地重试 */
    private static final Set<String> SEARCH_TOOLS = Set.of("knowledge_search", "knowledge_search_deep");

    /** 控制类工具：换角色、退会话、新会话，一轮一次 */
    private static final Set<String> CONTROL_TOOLS = Set.of("change_role", "exit_session", "new_chat");

    /**
     * 不计数名单：真正落库的那一步。
     * 拦它会让用户点了确认却不知道成没成，比多调一次危险得多。
     * 预约的确认/取消/签到/离馆都走同一个工具，靠 action 参数区分。
     */
    private static final Set<String> NO_COUNT_TOOLS = Set.of("library_confirm_action");

    private static final String PREPARE_PREFIX = "library_prepare_";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 判重用的规范化输出：对象键递归排序，保证 {"a":1,"b":2} 与 {"b":2,"a":1} 同指纹 */
    private static final ObjectWriter CANONICAL = MAPPER.writer()
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private final ToolGuardProperties properties;

    private final Cache<String, TurnUsage> turns = Caffeine.newBuilder()
            .expireAfterAccess(RETENTION)
            .build();

    /** 供单测与非 Spring 场景直接 new；生产走下面带配置的构造器 */
    public ToolCallGuard() {
        this(new ToolGuardProperties());
    }

    @Autowired
    public ToolCallGuard(ToolGuardProperties properties) {
        this.properties = properties;
    }

    /**
     * 判定一次工具调用，放行返回 {@code null}，拦截返回要回给模型的拒绝文案。
     *
     * <p>三步，顺序不可换：不计数名单放行 → 超配额拦 → 同参数重复拦。
     */
    public String rejectReason(Map<String, Object> toolContext, String toolName, String arguments) {
        if (!properties.isEnabled()) {
            return null;
        }
        if (NO_COUNT_TOOLS.contains(toolName)) {
            return null;
        }
        String key = ToolCallActivityRegistry.keyOf(toolContext);
        if (key == null) {
            // 网页链路历史上缺 ownerId/轮次号时就是这条分支；不计数，直接放行
            return null;
        }
        return turns.get(key, k -> new TurnUsage())
                .admit(toolName, quotaOf(toolName), fingerprint(arguments));
    }

    /**
     * 撤销一次刚记下的调用：工具被<b>自己的语义门</b>拒绝时调用（例如 deep 的"先调 T1"）。
     *
     * <p><b>为什么必须有</b>：护栏在工具执行<b>之前</b>计数，而语义门在工具<b>内部</b>。
     * 不撤销的话，一次"被语义门拒掉"的调用会白吃本轮配额：模型按拒绝文案改正后重试，
     * 反而被护栏以"本轮已调用 N 次"拦住，工具这一轮就彻底用不了了。
     * 实测 2026-11-28：模型并行发出 T1+T2，T2 被条件②拒 → 计数已记 → 改正后重试被护栏拦死。
     *
     * <p>只撤销计数与该工具的参数指纹（同参数重试要放行）；不影响其它工具。
     */
    public void refund(Map<String, Object> toolContext, String toolName) {
        if (!properties.isEnabled() || NO_COUNT_TOOLS.contains(toolName)) {
            return;
        }
        String key = ToolCallActivityRegistry.keyOf(toolContext);
        if (key == null) {
            return;
        }
        TurnUsage usage = turns.getIfPresent(key);
        if (usage != null) {
            usage.refund(toolName);
        }
    }

    /** 分类配额。未知工具按查询类算，给 3 而不是 1，避免误杀合理追问。 */
    int quotaOf(String toolName) {        if (SEARCH_TOOLS.contains(toolName)) {
            return SEARCH_QUOTA;
        }
        if (toolName != null && toolName.startsWith(PREPARE_PREFIX)) {
            return PREPARE_QUOTA;
        }
        if (CONTROL_TOOLS.contains(toolName)) {
            return CONTROL_QUOTA;
        }
        return QUERY_QUOTA;
    }

    /**
     * 参数指纹：解析 → 键排序 → 重新序列化 → SHA-256。
     * 直接比字符串会让空格、字段顺序不同的同一调用逃过判重。
     *
     * <p>解析失败（模型给了非法 JSON）退化为原串哈希：宁可判重偏宽松，也不能因为护栏自己抛异常中断对话。
     */
    static String fingerprint(String arguments) {
        if (!StringUtils.hasText(arguments)) {
            return sha256("empty");
        }
        try {
            Object parsed = MAPPER.readValue(arguments, Object.class);
            return sha256(CANONICAL.writeValueAsString(parsed));
        } catch (Exception e) {
            return sha256(arguments.trim());
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // 理论上不会发生；真发生就让判重按原文长度退化，不影响调用继续
            return Integer.toHexString(text.hashCode()) + ":" + text.length();
        }
    }

    /** 一轮对话里同一 owner 的工具使用情况。所有读写都在实例锁内，执行器是顺序的也用锁兜住并发。 */
    static final class TurnUsage {

        private final Map<String, Integer> counts = new HashMap<>();

        private final Set<String> seenCalls = new HashSet<>();

        /**
         * @return 放行返回 null；拦截返回拒绝文案
         */
        synchronized String admit(String toolName, int quota, String fingerprint) {
            int used = counts.getOrDefault(toolName, 0);
            if (used >= quota) {
                return "本轮已调用 " + toolName + " " + used + " 次，达到上限。请基于上面已返回的结果回答；"
                        + "信息不足就如实告诉用户，不要重复调用同一工具。";
            }
            if (!seenCalls.add(toolName + "@" + fingerprint)) {
                return "本轮已用相同参数调用过 " + toolName + "，结果就是上一条工具返回的内容，直接使用即可。";
            }
            counts.put(toolName, used + 1);
            return null;
        }

        /** 撤销该工具的一次计数与全部参数指纹（被语义门拒绝的调用不算数） */
        synchronized void refund(String toolName) {
            int used = counts.getOrDefault(toolName, 0);
            if (used > 0) {
                counts.put(toolName, used - 1);
            }
            seenCalls.removeIf(seen -> seen.startsWith(toolName + "@"));
        }
    }

    /** 仅用于单测断言，生产代码不读。 */
    int usedCount(String key, String toolName) {
        TurnUsage usage = turns.getIfPresent(key);
        if (usage == null) {
            return 0;
        }
        synchronized (usage) {
            return usage.counts.getOrDefault(toolName, 0);
        }
    }

    /** 仅用于单测清理，避免用例之间串状态。 */
    void reset() {
        turns.invalidateAll();
    }

    /** 供日志/排查用：当前护栏是否生效。 */
    boolean enabled() {
        return properties.isEnabled();
    }
}
