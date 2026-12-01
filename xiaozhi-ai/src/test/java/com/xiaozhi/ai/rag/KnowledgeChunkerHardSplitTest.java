package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 钉住硬切的两道守卫与分类贴边观测（方案 §3.6 的 ①②③④ + P2-1）。
 *
 * <p><b>为什么补这一组</b>：阶段 3 只用"73 篇跑完没卡死"当证据，没写单测。
 * 而死循环与尾碎片恰好属于"当前语料碰不到、换一批资料就发作"的缺陷 ——
 * 拿跑通当证据不够，必须把边界钉死。
 *
 * <p>四条依次对应：重叠正确 / 短文本不动 / 不死循环 / 不产短尾块。
 */
class KnowledgeChunkerHardSplitTest {

    /** AUTO 的硬上限：512 × 4/3 = 683 token。 */
    private static final int LIMIT = 683;

    @Test
    @DisplayName("① 1200 字无标点文本：硬切触发、相邻片重叠 100 字、每片不超上限")
    void noPunctuationTextGetsOverlapAndStaysUnderLimit() {
        String text = "测".repeat(1200);

        List<String> pieces = KnowledgeChunker.hardSplit(text, LIMIT);

        assertThat(pieces).hasSizeGreaterThanOrEqualTo(2);
        assertThat(pieces).allSatisfy(p -> assertThat(KnowledgeChunker.numTokens(p)).isLessThanOrEqualTo(LIMIT));

        // 第二片开头必须等于第一片末尾 100 字 —— 证明重叠真的落进内容，而不是顺接
        String first = pieces.get(0);
        String second = pieces.get(1);
        assertThat(first.length()).isGreaterThan(200);
        assertThat(second).startsWith(first.substring(first.length() - 100));
    }

    @Test
    @DisplayName("② 带标点的短文本：一刀不切，内容逐字不变")
    void punctuatedTextBelowLimitIsUntouched() {
        String text = "第一条 为规范管理，制定本办法。第二条 本办法适用于全校各单位。第三条 解释权归学校办公室。";

        List<String> pieces = KnowledgeChunker.hardSplit(text, LIMIT);

        assertThat(pieces).hasSize(1);
        assertThat(pieces.get(0)).isEqualTo(text.trim());
    }

    @Test
    @Timeout(5)
    @DisplayName("③ 极短窗口（切点小于重叠长度）：不死循环")
    void tinyWindowDoesNotLoopForever() {
        String text = "测".repeat(500);

        // tokenLimit=20 → 每刀约 25 字，远小于 OVERLAP_CHARS=100。
        // 若回退量没被 MIN_ADVANCE_CHARS 兜住，rest 不会缩短，这里会挂到超时
        List<String> pieces = KnowledgeChunker.hardSplit(text, 20);

        assertThat(pieces).isNotEmpty();
        assertThat(pieces.size()).isLessThan(100);
        assertThat(pieces).allSatisfy(p -> assertThat(p).isNotEmpty());
    }

    @Test
    @DisplayName("④ 末段不足合并下限：重叠退化为 0，不制造新的短块")
    void overlapDropsWhenTailTooShort() {
        String rest = "测".repeat(1000);

        // 剩余 50 字，低于 MERGE_FLOOR_TOKENS=218 → 不许重叠
        assertThat(KnowledgeChunker.overlapFor(rest, 950)).isZero();
        // 剩余 500 字，正常 → 回退满 100 字
        assertThat(KnowledgeChunker.overlapFor(rest, 500)).isEqualTo(100);
        // 切点在头 / 在尾：都不重叠
        assertThat(KnowledgeChunker.overlapFor(rest, 0)).isZero();
        assertThat(KnowledgeChunker.overlapFor(rest, rest.length())).isZero();
    }

    @Test
    @DisplayName("贴边观测：条款达阈值 75% 时回调一次，且判定结果不变（P2-1）")
    void nearBoundaryCallbackFiresWithoutChangingType() {
        List<String> messages = new ArrayList<>();
        KnowledgeChunker.setNearBoundaryWatcher(messages::add);
        try {
            // 4 条「第X条」= LAW 阈值 5 的 80%，贴边但未命中
            String text = "第一条 甲\n第二条 乙\n第三条 丙\n第四条 丁\n" + "填充正文。".repeat(200);

            KnowledgeChunker.DocType type = KnowledgeChunker.classify(text);

            assertThat(messages).isNotEmpty();
            assertThat(messages.get(0)).contains("条款=4");
            assertThat(type).isNotEqualTo(KnowledgeChunker.DocType.LAW);
        } finally {
            KnowledgeChunker.setNearBoundaryWatcher(null);
        }
    }

    @Test
    @DisplayName("贴边观测：条款远超阈值时不报（150% 上界，防噪音）")
    void farAboveThresholdDoesNotWarn() {
        List<String> messages = new ArrayList<>();
        KnowledgeChunker.setNearBoundaryWatcher(messages::add);
        try {
            // 17 条「第X条」= LAW 阈值 5 的 340%，属于"远远满足判据"，不该报贴边
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= 17; i++) {
                sb.append("第").append(i).append("条 内容").append(i).append('\n');
            }
            sb.append("填充正文。".repeat(200));

            KnowledgeChunker.DocType type = KnowledgeChunker.classify(sb.toString());

            assertThat(type).isEqualTo(KnowledgeChunker.DocType.LAW);
            assertThat(messages).isEmpty();
        } finally {
            KnowledgeChunker.setNearBoundaryWatcher(null);
        }
    }
}
