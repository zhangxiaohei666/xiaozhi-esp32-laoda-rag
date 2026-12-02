package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 钉住 2026-12-01 阶段 3 的三件事：相邻块重叠裁剪、渲染格式不变、token 口径换算。
 *
 * <p><b>为什么值得测</b>：
 * <ul>
 *   <li>重叠裁剪是 OVERLAP 切法的配套。OVERLAP 把前块尾巴复制到后块开头（100 字），
 *       两块同时召回就会把同一段话念两遍。裁多了伤正文、裁少了白占预算，边界必须钉死。</li>
 *   <li>渲染格式被 {@code knowledge_search_deep} 的四条件门用正则依赖（首行必须以
 *       「知识库命中」开头、分数必须是两位小数），改结构就会让 deep 全线失效。</li>
 *   <li>注入预算从字符改 token 后，{@code charWindow} 必须与 {@code numTokens} 严格互逆，
 *       否则"说好 683 token"实际塞进去 800。</li>
 * </ul>
 */
class KnowledgeHitOverlapTest {

    private static Document doc(String docId, int chunkIndex, String text) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("doc_id", docId);
        meta.put("chunk_index", String.valueOf(chunkIndex));
        meta.put("title", "测试篇");
        meta.put("heading", "测试篇");
        return Document.builder().text(text).metadata(meta).build();
    }

    // ============================================================ 重叠裁剪

    @Test
    @DisplayName("裁剪：前块以当前块开头 30+ 字结尾时，把这截重复去掉")
    void trimsLeadingOverlap() {
        String tail = "这是上一块的结尾，一共三十多个字，用来验证裁剪逻辑是否真的生效，谢谢配合。";
        String prev = "上一块的正文……" + tail;
        String cur = tail + "这是本块的正文开始。";

        String out = KnowledgeHitRenderer.trimLeadingOverlap(prev, cur);

        assertThat(out).isEqualTo("这是本块的正文开始。");
    }

    @Test
    @DisplayName("裁剪：两块各说各的，一个字都不动")
    void keepsTextWhenNoOverlap() {
        String prev = "第一块讲图书馆开馆时间，冬季上午八点到十一点五十，下午两点半到九点半。";
        String cur = "第二块讲借阅册数，学生每卡六册、教师十册，借期三十天和九十天。";

        assertThat(KnowledgeHitRenderer.trimLeadingOverlap(prev, cur)).isEqualTo(cur);
    }

    @Test
    @DisplayName("裁剪：重复不足 20 字当巧合同头，不裁")
    void keepsShortCoincidence() {
        String prev = "前块结尾正好是这几个字：第五条";
        String cur = "第五条 学生应当遵守下列规定。";

        assertThat(KnowledgeHitRenderer.trimLeadingOverlap(prev, cur)).isEqualTo(cur);
    }

    @Test
    @DisplayName("只裁同文档相邻块：跨文档、隔块一律不动")
    void trimsOnlyAdjacentSameDoc() {
        String tail = "重叠段落重叠段落重叠段落重叠段落重叠段落重叠段落重叠段落重叠";
        String prevBody = "前块正文。" + tail;
        String curBody = tail + "后块正文。";

        List<Document> documents = List.of(
                doc("7", 0, prevBody),
                doc("7", 1, curBody),
                doc("7", 2, curBody),
                doc("8", 1, curBody));
        List<String> bodies = new ArrayList<>(List.of(prevBody, curBody, curBody, curBody));

        KnowledgeHitRenderer.trimAdjacentOverlaps(documents, bodies, documents.size());

        assertThat(bodies.get(0)).isEqualTo(prevBody);
        assertThat(bodies.get(1)).isEqualTo("后块正文。");
        assertThat(bodies.get(2)).isEqualTo(curBody);
        assertThat(bodies.get(3)).isEqualTo(curBody);
    }

    // ============================================================ 渲染格式

    @Test
    @DisplayName("渲染格式钉死：首行 + 条目 + 规则段位置")
    void renderFormatStable() {
        Map<String, Object> meta = new HashMap<>();
        meta.put("doc_id", "1");
        meta.put("chunk_index", "0");
        meta.put("title", "测试篇");
        meta.put("heading", "测试篇");
        Document d = Document.builder()
                .text("测试篇\n冬季 8:00-11:50")
                .metadata(meta)
                .score(0.81)
                .build();

        String out = KnowledgeHitRenderer.renderHits(List.of(d));

        assertThat(out).startsWith("知识库命中 1 条（最高相似度 0.81）：\n\n[1] (相似度 0.81) 《测试篇》");
        assertThat(out).contains("冬季 8:00-11:50");
        assertThat(out).contains("以上是知识库返回的资料");
        // 正文里的 heading 前缀要被剥掉，不能念两遍
        assertThat(out).doesNotContain("测试篇\n冬季");
    }

    // ============================================================ token 口径

    @Test
    @DisplayName("token 换算：charWindow 给的前缀刚好不超上限，再多一个字就超")
    void charWindowIsExact() {
        String text = "中文".repeat(600); // 1200 个汉字 ≈ 800 token，超过 683
        int w = KnowledgeChunker.charWindow(text, 683);

        assertThat(w).isLessThan(text.length());
        assertThat(KnowledgeChunker.numTokens(text.substring(0, w))).isLessThanOrEqualTo(683);
        assertThat(KnowledgeChunker.numTokens(text.substring(0, w + 1))).isGreaterThan(683);
    }

    @Test
    @DisplayName("token 换算：不超上限时原样返回全长")
    void charWindowKeepsShortText() {
        String text = "短文本。";
        assertThat(KnowledgeChunker.charWindow(text, 683)).isEqualTo(text.length());
    }

    // ============================================================ 硬切告警

    @Test
    @DisplayName("硬切告警：超长无标点文本触发一次回调，正常文本一次都不触发")
    void hardSplitWarnsOnlyWhenTriggered() {
        List<String> messages = new ArrayList<>();
        KnowledgeChunker.setHardSplitWatcher(messages::add);
        try {
            // 1250 个无句末标点的汉字 ≈ 833 token，按 683 上限必切
            KnowledgeChunker.hardSplit("无标点文本".repeat(250), 683);
            assertThat(messages).isNotEmpty();
            assertThat(messages.get(0)).contains("硬切");

            messages.clear();
            KnowledgeChunker.hardSplit("第一句话。第二句话。", 683);
            assertThat(messages).isEmpty();
        } finally {
            KnowledgeChunker.setHardSplitWatcher(null);
        }
    }
}
