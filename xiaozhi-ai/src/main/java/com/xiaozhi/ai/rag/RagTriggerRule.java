package com.xiaozhi.ai.rag;

import java.util.Locale;

/**
 * 「这一轮该不该查知识库」的规则判断（2026-11-29 新增）。
 *
 * <p><b>为什么需要它</b>：2026-11-23 工具化后，要不要检索完全交给模型自行判断。
 * 2026-11-28 全量实测：27 条自然提问只有 8 条（29.6%）调了检索，调了的答对 93.8%、
 * 没调的只有 23.7% —— 瓶颈不在检索链路，在「模型压根没查」。
 *
 * <p>2026-11-29 第一轮补救只改提示词（系统提示 + 工具描述「读结果」段），触发率 29.6% → 33.3%；
 * 再把工具描述的「何时调用」改成硬清单，升到 48.1%，仍未达标。qwen-flash 对长指令的遵循
 * 边际递减，于是把「要不要查」这一步从模型手里收回到代码：命中本校实体词就在本轮末尾追加
 * 一条强制指令（{@link #HINT}）。<b>不进系统提示</b>——{@code Conversation.roleSystemMessage}
 * 有「会话内必须保持不变」的约束（prefix cache 与一致性都依赖它）。
 *
 * <p><b>代价与取舍</b>：字符串匹配一定会误判，但两个方向的代价不对称 ——
 * 多查一次是 200~600ms，答错一个数字是用户按错误信息去办事。所以规则有意放宽，
 * 同时用 {@link #EXPLICIT_DENY} 尊重用户「别查」的明确要求。
 *
 * <p><b>不做什么</b>：不判「是不是疑问句」（提到「图书馆」基本就是在问图书馆的事）；
 * 不上向量（这一步要零延迟、可预测、可单测）。
 */
public final class RagTriggerRule {

    /** Agentic 模式的强制指令：让模型自己去调工具；空串 = 不注入 */
    static final String HINT =
            "★ 本轮问题涉及本校的具体事实，必须先用 knowledge_search 检索知识库再回答，不许凭记忆直接答。"
            + "检索不到就如实说知识库里没有这条，不要编造具体的时间、数字、金额、地点、人名。";

    /**
     * 管道模式的强制指令（2026-12-05 新增）：资料由代码提前查好并注入，模型不必再自己发起常规检索。
     *
     * <p><b>为什么必须有这一版</b>：{@link #HINT} 里点名了 {@code knowledge_search}，
     * 而管道化后该工具已停止注册（{@code xiaozhi.rag.t1-tool.enabled=false}）。
     * 若继续下发旧指令，模型会去调一个不存在的工具 —— 要么产生"工具不存在"的失败回执，
     * 要么陷入"想查查不到"的空转，还会与上面注入的资料互相矛盾。
     *
     * <p><b>为什么不能说"不要调用检索工具"</b>：这条指令是<b>权重最高</b>的一条（紧邻决策点）。
     * 若明令禁止调工具，就会把 {@code knowledge_search_deep} 也一并封死 ——
     * 而"资料没答到、换个说法可能查到"正是 deep 唯一有价值的场景，等于把目标场景堵死。
     * 所以这里只否定"重新发起常规检索"，不禁 deep。
     */
    static final String HINT_PIPELINE =
            "★ 本轮问题涉及本校的具体事实，知识库资料已自动检索并放在上面的「参考资料」里。"
            + "先直接看资料回答，不要再说「我去查一下」。"
            + "资料确实没答到这个问题时，可以再用 knowledge_search_deep 换一个说法深挖一次。"
            + "资料里没有这条，就如实说知识库里没有——**说完就停**，"
            + "不要补「但是」「一般来说」「按规定」「系统是…的」这类规则结论。"
            + "特别是问「能不能做、允不允许」时，资料没写就只说没写，"
            + "不许替学校回答（例如「没预约的座位可以坐」「系统不锁」都是编造）。"
            + "用户追问「你确定吗」「我问的是这个」时也不许改口，没查到就是没查到。"
            + "不要编造具体的时间、数字、金额、地点、人名。";

    /**
     * 本校实体词：出现即视为涉校事实。
     *
     * <p>宁可宽：这些词单独出现时，用户几乎都在问本校的事。
     * 刻意不收的词：单字「点」（会命中「现在几点」）、「打印」（会命中「打印这份文件」）、
     * 「毕业」（会命中「毕业后干什么」）—— 改成「打印店」「毕业手续」这类组合词。
     */
    private static final String[] CAMPUS_ENTITIES = {
            // 图书馆
            "图书馆", "图书", "借书", "还书", "续借", "借阅", "馆藏", "藏书",
            "自习", "朗读", "座位", "研讨室", "阅览室",
            // 宿舍
            "宿舍", "寝室", "宿管", "熄灯", "门禁", "开水房", "澡堂", "浴室", "报修",
            // 餐饮与卡
            "食堂", "餐厅", "饭菜", "一卡通", "饭卡", "校园卡",
            // 医疗
            "校医院", "医保", "报销", "转诊", "门诊", "住院",
            // 体育
            "体育馆", "操场", "体育场", "羽毛球场", "游泳馆",
            // 网络与账号
            "校园网", "wifi", "vpn", "统一身份", "教务系统",
            // 出行与生活
            "校车", "班车", "快递", "打印店", "复印",
            "校门", "东门", "南门", "西门", "北门",
            // 学籍与事务
            "教务处", "学籍", "学分", "选课", "奖学金", "助学金", "助学贷款",
            "走读", "离校", "毕业手续", "学费", "住宿费",
            // 实验室
            "实验室", "仪器",
            // 泛校与班级（2026-12-02 补）：B37「班级群怎么加」、B39「学校附近有什么好吃的」
            // 不含任何实体词，规则不触发，模型判定成闲聊后直接编——加这三个词兜住。
            // 「学校」「校园」是弱词但安全：A 组 45 条寒暄/常识里没有一条含它们。
            "学校", "校园", "班级",
    };

    /** 用户明确说「别查」：命中即放行，哪怕含实体词（A 组 45 条里有 3 条专门测这个） */
    private static final String[] EXPLICIT_DENY = {
            "不要查", "别查", "不用查", "不要检索", "别检索", "不用检索",
            "不要用知识库", "别用知识库", "不用知识库", "不要资料", "随便聊", "聊点别的",
    };

    private RagTriggerRule() {
    }

    /**
     * 这轮要不要强制检索：空问句 / 寒暄 / 用户说别查 → false；含本校实体词 → true。
     */
    public static boolean needsKnowledge(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        if (RagQueryRewrite.isSmallTalk(question)) {
            return false;
        }
        String q = question.toLowerCase(Locale.ROOT);
        for (String deny : EXPLICIT_DENY) {
            if (q.contains(deny)) {
                return false;
            }
        }
        for (String entity : CAMPUS_ENTITIES) {
            if (q.contains(entity)) {
                return true;
            }
        }
        return false;
    }

    /** 需要时返回 {@link #HINT}（Agentic 模式），否则空串（调用方据此决定加不加 SystemMessage） */
    public static String hintFor(String question) {
        return hintFor(question, false);
    }

    /**
     * 需要时按模式返回指令，否则空串。
     *
     * <p><b>为什么模式走参数而不是静态开关</b>：本类刻意保持无状态（私有构造器 + 全静态方法），
     * 静态可变状态会带来多用户并发互相污染、单测之间要手工 reset、启动时序依赖等问题。
     * 调用方（{@code Conversation.messages}）从 {@code ConversationContext.ragPipelineMode}
     * 拿到每轮的模式再传进来，天然按请求隔离。
     *
     * @param pipelineMode true = 管道模式（资料已由代码查好，禁止再调检索工具）
     */
    public static String hintFor(String question, boolean pipelineMode) {
        return needsKnowledge(question) ? (pipelineMode ? HINT_PIPELINE : HINT) : "";
    }
}
