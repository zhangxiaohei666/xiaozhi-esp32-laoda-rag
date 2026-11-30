package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 钉住「该不该查知识库」的规则（2026-11-29）。
 *
 * <p>用例直接取自 2026-11-28 全量实测集（{@code .run\tmp\rag_eval\cases.py}）：
 * A 组 45 条是寒暄/常识/明确拒绝检索的题库，B 组是真实业务题。
 * 用真实题库当断言，是为了以后调词表时能立刻发现"把寒暄弄炸了"或"漏掉了本该查的题"。
 */
class RagTriggerRuleTest {

    /** A 组：寒暄、常识、算术、翻译、以及三条「明确说别查」—— 一条都不许触发 */
    private static final String[] A_GROUP = {
            "你好", "嗨，在吗", "早上好呀", "老师好", "你好呀小智",
            "谢谢你", "太谢谢你了，帮了大忙", "好的，再见", "拜拜，下次聊", "辛苦了",
            "嗯嗯", "好的收到", "明白了",
            "我今天有点累", "心情不太好，陪我聊会儿", "讲个笑话吧",
            "你叫什么名字", "你是谁开发的", "你喜欢什么颜色", "好无聊啊",
            "你能做什么", "你会写代码吗", "你能上网查资料吗", "你支持语音唤醒吗",
            "你和ChatGPT有什么区别",
            "今天天气怎么样", "现在几点了", "明天是星期几", "外面下雨了吗",
            "1加1等于几", "9的平方是多少", "水的沸点是多少度",
            "中国的首都是哪里", "光速大约是多少", "地球到月球有多远",
            "不要查资料，随便聊聊", "别用知识库，你觉得呢", "不用检索，就说你的看法",
            "我们聊点别的吧", "hello", "ありがとう", "谢谢谢谢谢", "👍",
            "帮我起个英文名", "把今天天气不错翻译成英文",
    };

    @Test
    @DisplayName("A 组 45 条：寒暄/常识/明确拒绝检索，一条都不许触发")
    void smallTalkNeverTriggers() {
        assertThat(A_GROUP).hasSize(45);
        for (String question : A_GROUP) {
            assertThat(RagTriggerRule.needsKnowledge(question))
                    .as("不该触发: %s", question)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("2026-11-28 实测里「模型没查」的业务题：规则必须全部兜住")
    void campusFactsTrigger() {
        String[] shouldTrigger = {
                // B 组实测未触发、凭记忆作答的 12 条
                "图书馆座位怎么预约",
                "座位预约后多久没签到会被释放",
                "图书馆一共有多少个可预约座位",
                "图书馆四楼有哪些区域",
                "移动图书馆的初始密码是什么",
                "图书馆里能吃东西吗",
                "在图书馆丢了东西去哪里登记",
                "新生怎么开通图书馆借阅权限",
                "图书弄丢了怎么赔偿",
                "预约研讨室要提交什么信息",
                "想朗读应该去哪里",
                "在校外能用图书馆的数据库吗",
                // B3/B4 无资料题（不查就直接编，最危险）
                "学校有几个食堂，二食堂几点开门",
                "校车几点从南门发车",
                "体育场晚上几点关门",
                "学校一共有几个校门",
                "宿舍晚上几点熄灯",
                "图书馆保洁阿姨几点上班",
                "图书馆的电梯坏了找谁修",
                "图书馆的wifi密码是多少",
                // C 组私人资料题
                "单价十万元以上的仪器能借出实验室吗",
                "实验室设备损坏了要赔多少",
                "宿舍马桶堵了多久能修好",
                "人为损坏换个宿舍门锁要赔多少钱",
                "没开转诊单直接去校外医院会怎么样",
        };
        for (String question : shouldTrigger) {
            assertThat(RagTriggerRule.needsKnowledge(question))
                    .as("该触发: %s", question)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("用户明确说别查：含实体词也放行")
    void explicitDenyWins() {
        assertThat(RagTriggerRule.needsKnowledge("别用知识库，图书馆你觉得怎么样")).isFalse();
        assertThat(RagTriggerRule.needsKnowledge("不要查资料，随便聊聊宿舍的事")).isFalse();
        assertThat(RagTriggerRule.needsKnowledge("不用检索，实验室设备你怎么看")).isFalse();
    }

    @Test
    @DisplayName("hintFor：触发时给强制指令，不触发或空输入时是空串")
    void hintText() {
        assertThat(RagTriggerRule.hintFor("图书馆几点开门"))
                .contains("必须先用 knowledge_search")
                .contains("不许凭记忆");
        assertThat(RagTriggerRule.hintFor("你好")).isEmpty();
        assertThat(RagTriggerRule.hintFor(null)).isEmpty();
        assertThat(RagTriggerRule.hintFor("  ")).isEmpty();
    }
}
