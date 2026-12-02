package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 钉住 <b>split 的对外契约</b>：委托 {@link KnowledgeChunker}，标题不作切点、token 预算决定切点、零重叠。
 *
 * <p><b>2026-11-30 M1 重写</b>。此前这里钉的是旧切法的三个数字（600 目标 / 800 硬切 / 80 重叠）
 * 和"标题即切点"，切块器接入后这些断言全部不再成立 —— 不是回归，是契约换了：
 * <ul>
 *   <li>标题只用来挂祖先链，<b>不再产生切点</b>（RAGFlow hierarchical_merge 口径）；</li>
 *   <li>切点由 token 预算决定：512 目标 / 683 硬上限，中文约 1.5 字/token，
 *       所以单块正文上限约 1024 汉字，而不是旧的 800；</li>
 *   <li>重叠默认 <b>0</b>（对齐 RAGFlow），旧的 80 字重叠只在 {@code splitLegacy} 里还有。</li>
 * </ul>
 *
 * <p>切块器自身的语义规则（LAW 不劈条、TABLE 重抄表头、QA 一问一答……）由
 * {@code KnowledgeChunkerTest} 的 26 例覆盖，这里只测"生产入口有没有正确接上"。
 */
class DocumentIngestServiceSplitTest {

    /**
     * 单块 token 上限：683（=512×4/3）+ 标题路径余量。
     *
     * <p><b>不能按字数断言</b>：中文 1.5 字/token、数字与英文 4 字符/token，
     * 同样 683 token，纯中文约 1024 字，带编号的文本能到 1200 字以上。
     */
    private static final int TOKEN_HARD_CAP = 760;

    @Test
    @DisplayName("委托切块器：短文整篇一块，并带回切法类型 docType")
    void delegatesToChunkerAndCarriesDocType() {
        String md = String.join("\n",
                "# 图书馆使用规则",
                "",
                "## 开放时间",
                "- 周一至周五：8:00 - 22:00",
                "",
                "## 借阅规则",
                "- 本科生一次最多借 10 册");

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(md);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).docType()).isEqualTo("ONE");
        assertThat(chunks.get(0).heading()).contains("图书馆使用规则");
    }

    @Test
    @DisplayName("标题不作切点：两个小节合成一块，两段正文都在")
    void headingIsNotASplitPoint() {
        String md = String.join("\n",
                "# 图书馆使用规则",
                "",
                "## 开放时间",
                "- 周一至周五：8:00 - 22:00",
                "",
                "## 借阅规则",
                "- 本科生一次最多借 10 册");

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(md);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).contains("周一至周五").contains("本科生");
    }

    @Test
    @DisplayName("标题文字只作 heading 前缀拼一次，不在正文里重复")
    void headingTextNotDuplicatedInBody() {
        String md = String.join("\n", "## 开放时间", "周一至周五 8:00-22:00");

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(md);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text().split("开放时间", -1)).hasSize(2);
    }

    @Test
    @DisplayName("短文聚合：约 600 字（≈400 token）不切，仍是一块")
    void aggregatesUntilTarget() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            sb.append("这是一行大约三十个字的内容用来测试聚合行为编号").append(i).append("\n");
        }

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(sb.toString());

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text().length()).isGreaterThan(500);
    }

    @Test
    @DisplayName("长文档无标题：切多块，每块不超过 token 硬上限折算的字数")
    void splitsLongDocumentWithoutHeadings() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("第").append(i).append("行：这是一段用于测试长文档切块的文字内容，大约三十个字。\n");
        }

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(sb.toString());

        assertThat(chunks.size()).isGreaterThan(1);
        for (DocumentIngestService.Chunk c : chunks) {
            assertThat(KnowledgeChunker.numTokens(c.text())).isLessThanOrEqualTo(TOKEN_HARD_CAP);
        }
    }

    @Test
    @DisplayName("超长单段按 token 硬切，硬切路径带 100 字重叠（AUTO 设计；2026-12-02 校正旧断言）")
    void hardCutsOverlongParagraphWithBoundedOverlap() {
        // 用带编号的内容而不是同一个字重复：全同字符时"有没有重叠"根本测不出来
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            sb.append("片段").append(i).append("的正文内容");
        }
        String longPara = sb.toString();

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(longPara);

        assertThat(chunks.size()).isGreaterThan(1);
        for (DocumentIngestService.Chunk c : chunks) {
            assertThat(KnowledgeChunker.numTokens(c.text())).isLessThanOrEqualTo(TOKEN_HARD_CAP);
        }
        String first = chunks.get(0).text();
        String second = chunks.get(1).text();
        // 硬切路径按 ChunkConfig.AUTO.overlapChars=100 带重叠（overlapFor 返回 100，除非剩余不足
        // MERGE_FLOOR_TOKENS）：第二块开头应来自第一块尾部。旧断言"零重叠"与实现矛盾，已校正。
        assertThat(first).contains(second.substring(0, 20));
        // 重叠有上限：第二块开头 120 字不应完整出现在第一块里（100 字重叠 + 20 字余量）
        if (second.length() >= 120) {
            assertThat(first).doesNotContain(second.substring(0, 120));
        }
    }

    @Test
    @DisplayName("空内容 / 只有空行 → 0 块")
    void returnsEmptyForBlankInput() {
        assertThat(DocumentIngestService.split("")).isEmpty();
        assertThat(DocumentIngestService.split("   \n\n   ")).isEmpty();
    }

    @Test
    @DisplayName("只有标题没有正文 → 0 块（标题不当正文用）")
    void headingOnlyProducesNoChunk() {
        assertThat(DocumentIngestService.split("# 只有标题")).isEmpty();
    }

    @Test
    @DisplayName("文末残留也会落成一块")
    void flushesTailContent() {
        String md = String.join("\n", "## 小节", "一句话");

        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(md);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).contains("一句话");
    }

    @Test
    @DisplayName("无正文 H1 时用文件名兜底做标题（上传件常见）")
    void usesFallbackTitleWhenNoHeading() {
        List<DocumentIngestService.Chunk> chunks =
                DocumentIngestService.split("周一到周五全天开放，周末闭馆。", "值班安排");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).heading()).contains("值班安排");
    }

    // ============================================================ normalize（第四处修复）

    @Test
    @DisplayName("normalize 只压空格、保留制表符：Excel 粘贴表的结构信号不能丢")
    void normalizeKeepsTabs() {
        String raw = "部门\t周一\t周二\r\n图书馆\t8:00\t9:00";

        String out = DocumentIngestService.normalize(raw);

        assertThat(out).contains("\t");
        assertThat(out.split("\t", -1)).hasSize(5);
        assertThat(out).doesNotContain("\r");
    }

    @Test
    @DisplayName("制表符表格经 normalize + split 仍判为 TABLE，不被压成普通段落")
    void tabSeparatedTableStaysTable() {
        StringBuilder sb = new StringBuilder("值班表\n");
        for (int i = 0; i < 10; i++) {
            sb.append("部门").append(i).append("\t周一\t周二\t周三\n");
        }

        String normalized = DocumentIngestService.normalize(sb.toString());
        List<DocumentIngestService.Chunk> chunks = DocumentIngestService.split(normalized);

        assertThat(chunks).isNotEmpty();
        assertThat(chunks.get(0).docType()).isEqualTo("TABLE");
        assertThat(chunks.get(0).text()).contains("\t");
    }

    // ============================================================ 头部解析

    @Test
    @DisplayName("parseHeader 解析三个字段，遇到 --- 停止")
    void parsesHeaderFields() {
        String md = String.join("\n",
                "# 标题",
                "",
                "- 来源栏目：通知公告",
                "- 发文单位：人事处",
                "- 发布日期：2026-10-28",
                "- 原文链接：https://www.nyist.edu.cn/x",
                "---",
                "- 来源栏目：这是正文里的，不该被解析");

        DocumentIngestService.HeaderInfo header = DocumentIngestService.parseHeader(md);

        assertThat(header.category()).isEqualTo("通知公告");
        assertThat(header.publishDate()).isEqualTo("2026-10-28");
        assertThat(header.url()).isEqualTo("https://www.nyist.edu.cn/x");
    }

    @Test
    @DisplayName("parseHeader 只接受 yyyy-MM-dd 格式的日期，其他忽略")
    void rejectsNonStandardDate() {
        DocumentIngestService.HeaderInfo header = DocumentIngestService.parseHeader(
                "- 来源栏目：图书馆\n- 发布日期：2026年10月28日");

        assertThat(header.category()).isEqualTo("图书馆");
        assertThat(header.publishDate()).isEmpty();
    }

    @Test
    @DisplayName("parseHeader 对无头部的正文返回全空")
    void headerIsEmptyWhenMissing() {
        DocumentIngestService.HeaderInfo header =
                DocumentIngestService.parseHeader("# 标题\n\n正文内容，没有元信息");

        assertThat(header.category()).isEmpty();
        assertThat(header.publishDate()).isEmpty();
        assertThat(header.url()).isEmpty();
    }

    @Test
    @DisplayName("parseHeader null 安全")
    void headerNullSafe() {
        DocumentIngestService.HeaderInfo header = DocumentIngestService.parseHeader(null);

        assertThat(header.category()).isEmpty();
        assertThat(header.publishDate()).isEmpty();
        assertThat(header.url()).isEmpty();
    }
}