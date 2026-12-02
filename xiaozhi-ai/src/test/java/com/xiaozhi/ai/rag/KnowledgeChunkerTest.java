package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 钉住"按类型路由切块"的规则（2026-11-29 重构后）。
 *
 * <p><b>为什么值得测</b>：切块是检索质量的地基，改一个常量（750→600）会让所有已入库的块失效。
 * 旧实现对 69 篇语料只测出 3 个数字（600/800/80），制度被平切劈条、表格被切掉表头都没人发现。
 *
 * <p><b>这里钉的是"语义原子性"，不是字数</b>：
 * <ul>
 *   <li>LAW：任何一条都不能被劈开；块首必须是"第X条"或章名</li>
 *   <li>TABLE：表格整体搬运，超长拆表必须重抄表头</li>
 *   <li>QA：一问一答一块，不合并</li>
 *   <li>ONE：短文整篇一块</li>
 *   <li>GENERAL：标题边界切、句末标点切，不按字符硬劈</li>
 * </ul>
 */
class KnowledgeChunkerTest {

    // ============================================================ 路由

    @Test
    @DisplayName("分类：8 行以上表格 → TABLE（优先于 LAW，收费公示里也有'第X条'依据）")
    void classifiesTable() {
        StringBuilder sb = new StringBuilder("| 周次 | 日期 | 事项 |\n|---|---|---|\n");
        for (int i = 1; i <= 10; i++) {
            sb.append("| ").append(i).append(" | 9/").append(i).append(" | 教学安排 |\n");
        }
        assertThat(KnowledgeChunker.classify(sb.toString())).isEqualTo(KnowledgeChunker.DocType.TABLE);
    }

    @Test
    @DisplayName("分类：5 处以上'第X条' → LAW")
    void classifiesLaw() {
        StringBuilder sb = new StringBuilder("# 管理办法\n\n");
        for (int i = 1; i <= 6; i++) {
            sb.append("第").append(i).append("条 为规范管理，特制定本条规定内容。\n");
        }
        assertThat(KnowledgeChunker.classify(sb.toString())).isEqualTo(KnowledgeChunker.DocType.LAW);
    }

    @Test
    @DisplayName("分类：8 个以上问号行 → QA")
    void classifiesQa() {
        StringBuilder sb = new StringBuilder("# 常见问题\n\n");
        for (int i = 1; i <= 8; i++) {
            sb.append("问题").append(i).append("是什么？\n回答").append(i).append("如下。\n");
        }
        assertThat(KnowledgeChunker.classify(sb.toString())).isEqualTo(KnowledgeChunker.DocType.QA);
    }

    @Test
    @DisplayName("分类：900 字以内无结构 → ONE（整篇一块，不切）")
    void classifiesOne() {
        String text = "# 通知\n\n各单位：\n\n现将有关事项通知如下，请遵照执行。";
        assertThat(KnowledgeChunker.classify(text)).isEqualTo(KnowledgeChunker.DocType.ONE);
    }

    @Test
    @DisplayName("分类：超 900 字且无表格/条款/问答 → GENERAL")
    void classifiesGeneral() {
        StringBuilder sb = new StringBuilder("# 工作说明\n\n");
        for (int i = 0; i < 40; i++) {
            sb.append("这是第").append(i + 1).append("段用于测试的普通说明文字，内容没有特殊结构。\n");
        }
        assertThat(sb.length()).isGreaterThan(900);
        assertThat(KnowledgeChunker.classify(sb.toString())).isEqualTo(KnowledgeChunker.DocType.GENERAL);
    }

    // ============================================================ 五套切法

    @Test
    @DisplayName("ONE：短文整篇一块，大标题只出现在 heading 前缀里，正文不再重复")
    void oneWholeDocOneChunk() {
        String md = String.join("\n",
                "# 关于2026年国庆节放假安排的通知",
                "",
                "各单位：",
                "",
                "根据国务院办公厅通知精神，现将放假安排通知如下。",
                "",
                "一、放假时间",
                "",
                "10月1日至10月7日放假，共7天。");

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "10-通知公告");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.ONE);
        assertThat(plan.chunks()).hasSize(1);
        KnowledgeChunker.Chunk only = plan.chunks().get(0);
        assertThat(only.heading()).isEqualTo("关于2026年国庆节放假安排的通知");
        assertThat(only.text()).startsWith("关于2026年国庆节放假安排的通知\n");
        assertThat(only.text()).contains("10月1日至10月7日");
        // 标题行本身不能作为正文出现两次
        assertThat(only.text().split("关于2026年国庆节放假安排的通知", -1)).hasSize(2);
    }

    @Test
    @DisplayName("GENERAL：标题不作切点、只挂祖先链；切点仍由 token 预算决定")
    void generalSplitsAtHeading() {
        String md = String.join("\n",
                "# 图书馆使用规则",
                "",
                "## 开放时间",
                repeat("开放时间的具体说明，周一至周五八点到二十二点，周六九点到十七点。", 20),
                "",
                "## 借阅规则",
                repeat("借阅规则的具体说明，本科生一次最多借十册，研究生二十册，借期三十天。", 20));

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "5-图书馆使用规则");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.GENERAL);
        assertThat(plan.chunks()).hasSize(2);
        assertThat(plan.chunks().get(0).heading()).isEqualTo("图书馆使用规则 > 开放时间");
        assertThat(plan.chunks().get(1).heading()).isEqualTo("图书馆使用规则 > 借阅规则");
        for (KnowledgeChunker.Chunk chunk : plan.chunks()) {
            assertThat(chunk.text()).startsWith(chunk.heading() + "\n");
        }
    }

    @Test
    @DisplayName("LAW：任何一条都不被劈开，块首落在'第X条'上")
    void lawNeverCutsAnArticle() {
        StringBuilder sb = new StringBuilder("# 课程考核管理办法\n\n第一章 总则\n\n");
        for (int i = 1; i <= 16; i++) {
            sb.append("第").append(i).append("条 为规范课程考核管理，保障人才培养质量，")
                    .append("根据学校有关规定制定本条，具体内容包括考核方式、成绩记载、补考重修等事项，")
                    .append("【第").append(i).append("条末】").append("\n\n");
        }
        assertThat(sb.length()).isGreaterThan(900);   // 16 条 × 70 余字，远超目标块长

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "54-课程考核管理办法");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.LAW);
        assertThat(plan.chunks().size()).isGreaterThan(1);          // 确实切了，不是整篇一块
        for (KnowledgeChunker.Chunk chunk : plan.chunks()) {
            assertThat(bodyOf(chunk)).startsWith("第");                 // 块首不是半截句子
        }
        for (int i = 1; i <= 16; i++) {
            String head = "第" + i + "条 ";
            String tail = "【第" + i + "条末】";
            // 同一条的开头与结尾必须落在同一块里 —— 这才叫"没被劈开"
            long sameChunk = plan.chunks().stream()
                    .filter(c -> c.text().contains(head) && c.text().contains(tail))
                    .count();
            assertThat(sameChunk).as("第%d条被切到了两块里", i).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("TABLE：表格整体搬运，表头与数据同块（旧实现会把表切成裸数据块）")
    void tableKeepsHeaderTogether() {
        StringBuilder sb = new StringBuilder("# 校历\n\n| 周次 | 起止日期 | 主要安排 |\n|---|---|---|\n");
        for (int i = 1; i <= 15; i++) {
            sb.append("| 第").append(i).append("周 | 9月").append(i).append("日 | 教学周 |\n");
        }

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "52-校历");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.TABLE);
        assertThat(plan.chunks()).hasSize(1);
        String text = plan.chunks().get(0).text();
        assertThat(text).contains("| 周次 | 起止日期 | 主要安排 |");
        assertThat(text).contains("| 第15周 |");
    }

    @Test
    @DisplayName("TABLE：单表超硬上限时按行拆，但每一片都重抄表头")
    void oversizeTableRepeatsHeader() {
        StringBuilder sb = new StringBuilder("# 楼层分布\n\n| 楼层 | 区域 | 说明 |\n|---|---|---|\n");
        for (int i = 1; i <= 60; i++) {
            sb.append("| ").append(i).append(" 层 | 阅览区").append(i).append(" | 提供图书借阅与自习座位服务 |\n");
        }

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "12-楼层分布");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.TABLE);
        assertThat(plan.chunks().size()).isGreaterThan(1);
        for (KnowledgeChunker.Chunk chunk : plan.chunks()) {
            assertThat(chunk.text()).contains("| 楼层 | 区域 | 说明 |");   // 每片都有表头
            assertThat(chunk.text()).contains("|---|");                    // 连分隔行一起
        }
    }

    @Test
    @DisplayName("QA：一问一答一块，最后一条短问答也不并进上一条")
    void qaOnePerChunk() {
        StringBuilder sb = new StringBuilder("# 图书馆常见问题解答\n\n");
        for (int i = 1; i <= 8; i++) {
            sb.append("问题").append(i).append("：存包柜怎么用？\n")
                    .append("回答").append(i).append("：刷校园卡即可。\n\n");
        }

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "38-图书馆FAQ");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.QA);
        assertThat(plan.chunks()).hasSize(8);
        for (KnowledgeChunker.Chunk chunk : plan.chunks()) {
            assertThat(chunk.text().split("？", -1)).hasSize(2);     // 只有一个问号
            assertThat(chunk.text()).contains("回答");
        }
    }

    // ============================================================ 预处理

    @Test
    @DisplayName("元信息：三行重复信息（栏目/日期/链接）从正文剔除，文号保留")
    void stripsOnlyDuplicatedMetaLines() {
        String md = String.join("\n",
                "# 关于印发《学生学籍管理规定》的通知",
                "",
                "- 来源栏目：校务公开",
                "- 发布日期：2024-09-01",
                "- 原文链接：https://www.nyist.edu.cn/info/1037/12345.htm",
                "- 文号：南理工字〔2024〕55 号",
                "---",
                "第一条 为规范学生学籍管理，制定本规定。");

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "55-学籍管理规定");

        assertThat(plan.body()).doesNotContain("来源栏目");
        assertThat(plan.body()).doesNotContain("https://www.nyist.edu.cn");
        assertThat(plan.body()).doesNotContain("- 发布日期：");
        assertThat(plan.body()).contains("文号：南理工字〔2024〕55 号");   // payload 里没有，必须留
        assertThat(plan.body()).startsWith("# 关于印发");
    }

    @Test
    @DisplayName("元信息：手写稿没有 --- 时，同样剔掉开头连续的三行")
    void stripsMetaWithoutSeparator() {
        String md = String.join("\n",
                "- 来源栏目：图书馆",
                "- 发布日期：2026-11-01",
                "- 原文链接：https://lib.nyist.edu.cn/x",
                "",
                "# 座位预约",
                "",
                "在预约系统里选座。");

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "3-座位预约");

        assertThat(plan.body()).doesNotContain("来源栏目");
        assertThat(plan.body()).doesNotContain("lib.nyist.edu.cn");
        assertThat(plan.body()).contains("在预约系统里选座");
    }

    @Test
    @DisplayName("导航栏：正文开头连续 10 行以上短菜单行被整段剥掉")
    void stripsNavigationBar() {
        String md = String.join("\n",
                "# 图书馆常见问题",
                "",
                "本馆概况",
                "数字资源",
                "读者服务",
                "馆藏查询",
                "借阅服务",
                "空间预约",
                "科研支持",
                "教育培训",
                "党建园地",
                "联系我们",
                "正文第一句话。");

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "38-图书馆FAQ");

        assertThat(plan.body()).doesNotContain("数字资源");
        assertThat(plan.body()).doesNotContain("联系我们");
        assertThat(plan.chunks().get(0).text()).contains("正文第一句话");
    }

    @Test
    @DisplayName("导航栏：不足 10 行的短行不动（正常短句不能被当菜单吃掉）")
    void keepsShortRunThatIsNotNavigation() {
        String md = String.join("\n",
                "# 开馆时间",
                "",
                "周一至周五",
                "8:00-22:00",
                "",
                "周六周日",
                "9:00-17:00");

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "2-开馆时间");

        assertThat(plan.body()).contains("周一至周五");
        assertThat(plan.body()).contains("9:00-17:00");
    }

    // ============================================================ 标题截断与合并

    /** 实测语料里真实存在的 43 字长标题（应原样保留，不截） */
    private static final String REAL_LONG_TITLE =
            "关于南阳理工学院2025年7月1日至2026年6月30日本科班级学业导师考核结果的公示";

    @Test
    @DisplayName("实测最长的 43 字标题：零截断（45 上限的标定依据）")
    void realLongestTitleUntouched() {
        assertThat(REAL_LONG_TITLE.length()).isEqualTo(43);

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan("# " + REAL_LONG_TITLE + "\n\n正文内容。", "");

        assertThat(plan.chunks()).hasSize(1);
        assertThat(plan.chunks().get(0).heading()).isEqualTo(REAL_LONG_TITLE);
        assertThat(plan.chunks().get(0).heading()).doesNotContain("…");
    }

    @Test
    @DisplayName("病态长标题（>45）：保留末尾 + … 标记，总长 ≤45（公文实义词在后）")
    void capsPathologicalHeading() {
        String pathological = "关于开展2026年度图书馆古籍文献数字化保护与整理工作暨志愿者招募活动的实施方案讨论稿征求意见稿";
        assertThat(pathological.length()).isGreaterThan(45);

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan("# " + pathological + "\n\n正文内容。", "");

        String heading = plan.chunks().get(0).heading();
        assertThat(heading.length()).isLessThanOrEqualTo(45);
        assertThat(heading).startsWith("…");
        assertThat(heading).endsWith("征求意见稿");
    }

    @Test
    @DisplayName("路径累积超 62：从最外层丢（泛目录词），最内层保住")
    void capsAccumulatedPath() {
        String md = String.join("\n",
                "# 关于开展2026年度图书馆古籍文献保护工作实施方案的公告",
                "",
                "## 关于印发古籍文献数字化整理技术规范与操作指南的通知",
                "",
                "### 古籍修复室开放时间调整",
                "",
                repeat("古籍修复室开放时间调整的具体说明，寒暑假期间需要提前预约。", 40));

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "");

        assertThat(plan.chunks()).isNotEmpty();
        String heading = plan.chunks().get(0).heading();
        assertThat(heading.length()).isLessThanOrEqualTo(62);
        assertThat(heading).doesNotContain("关于开展2026年度");
        assertThat(heading).contains("古籍修复室开放时间调整");
    }

    @Test
    @DisplayName("二次合并：GENERAL 可跨标题（链在正文里）；LAW 只并同标题；QA 一律不并")
    void mergesOnlySameHeadingTail() {
        KnowledgeChunker.Chunk prev = new KnowledgeChunker.Chunk(
                "标题\n" + repeat("正文", 250), "标题", KnowledgeChunker.DocType.GENERAL);
        KnowledgeChunker.Chunk tail = new KnowledgeChunker.Chunk(
                "标题\n短尾巴", "标题", KnowledgeChunker.DocType.GENERAL);
        assertThat(KnowledgeChunker.mergeSmall(List.of(prev, tail), KnowledgeChunker.DocType.GENERAL))
                .hasSize(1);

        // RAGFlow book 的祖先链写进正文，跨标题合并不丢结构 → GENERAL 放开
        KnowledgeChunker.Chunk otherHeading = new KnowledgeChunker.Chunk(
                "另一个标题\n短尾巴", "另一个标题", KnowledgeChunker.DocType.GENERAL);
        assertThat(KnowledgeChunker.mergeSmall(List.of(prev, otherHeading), KnowledgeChunker.DocType.GENERAL))
                .hasSize(1);

        // LAW 的章名只在 heading 前缀里，跨章合并会把章名丢掉 → 不并
        KnowledgeChunker.Chunk lawPrev = new KnowledgeChunker.Chunk(
                "第一章\n" + repeat("正文", 250), "第一章", KnowledgeChunker.DocType.LAW);
        KnowledgeChunker.Chunk lawOther = new KnowledgeChunker.Chunk(
                "第二章\n短尾巴", "第二章", KnowledgeChunker.DocType.LAW);
        assertThat(KnowledgeChunker.mergeSmall(List.of(lawPrev, lawOther), KnowledgeChunker.DocType.LAW))
                .hasSize(2);

        KnowledgeChunker.Chunk qa = new KnowledgeChunker.Chunk(
                "标题\n短尾巴", "标题", KnowledgeChunker.DocType.QA);
        assertThat(KnowledgeChunker.mergeSmall(List.of(prev, qa), KnowledgeChunker.DocType.QA))
                .hasSize(2);
    }

    // ============================================================ 边界

    @Test
    @DisplayName("空输入 → 0 块，不抛异常")
    void blankInputProducesNoChunk() {
        assertThat(KnowledgeChunker.plan("", "").chunks()).isEmpty();
        assertThat(KnowledgeChunker.plan("   \n\n   ", "").chunks()).isEmpty();
    }

    @Test
    @DisplayName("整篇只有标题没有正文 → 0 块（不产'只有标题'的垃圾块）")
    void headingOnlyProducesNoChunk() {
        assertThat(KnowledgeChunker.plan("# 只有标题", "").chunks()).isEmpty();
    }

    @Test
    @DisplayName("整篇只有元信息头 → 不做兜底成空正文块，也不抛异常")
    void metaOnlyDocDoesNotCrash() {
        String md = String.join("\n",
                "- 来源栏目：通知公告",
                "- 发布日期：2026-10-23",
                "- 原文链接：https://www.nyist.edu.cn/x");
        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(md, "空壳");
        // 只剩元信息 → 0 块；不要求必须产出块，只要求不崩、不产带 URL 的脏块
        for (KnowledgeChunker.Chunk chunk : plan.chunks()) {
            assertThat(chunk.text()).doesNotContain("https://www.nyist.edu.cn");
        }
    }

    // ============================================================ 用户上传专项（2026-11-30）

    @Test
    @DisplayName("制表符表格（Excel/网页粘贴）→ TABLE，且 8:00 不被拆成标题")
    void tabTableFromPasteIsRecognised() {
        StringBuilder sb = new StringBuilder("实验室开放值班表\n星期\t上午\t下午\t值班老师\n");
        String[] days = {"周一", "周二", "周三", "周四", "周五", "周六", "周日", "节假日"};
        for (String d : days) {
            sb.append(d).append("\t8:00-12:00\t14:00-17:30\t张老师\n");
        }
        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "值班表");
        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.TABLE);
        assertThat(plan.chunks()).hasSize(1);
        assertThat(plan.chunks().get(0).text()).contains("8:00-12:00").doesNotContain("## 周一");
    }

    @Test
    @DisplayName("时间冒号不提升为标题：半角 8:00 与全角 8：50 都不拆")
    void timeColonIsNotPromoted() {
        String half = KnowledgeChunker.colonAsTitle("周一 8:00-12:00 开放，下午 14:00-17:30 也开放，晚上不开放");
        assertThat(half).doesNotContain("##");
        String full = KnowledgeChunker.colonAsTitle("读者需在次日8：50前通过门禁闸机刷卡入馆，系统自动完成签到");
        assertThat(full).doesNotContain("##");
    }

    @Test
    @DisplayName("编号小标题仍要提升（防回归）：4、借阅期限：… → ## 4、借阅期限")
    void numberedLabelColonStillPromoted() {
        String s = KnowledgeChunker.colonAsTitle(
                "4、借阅期限：教职工每册图书限借阅90天，学生每册图书限借阅期限30天，期满可续借");
        assertThat(s).startsWith("## 4、借阅期限");
    }

    @Test
    @DisplayName("纯文本 FAQ：首行短标题不单独成块，答句不被拆成 ## 答")
    void plainTextFaqKeepsTitleWithFirstQuestion() {
        String txt = String.join("\n",
                "校园卡常见问题",
                "问：校园卡丢了怎么办？",
                "答：先在办事大厅挂失，再带身份证到一卡通中心补办，补卡工本费二十元。",
                "问：校园卡怎么充值？",
                "答：可以在办事大厅线上充值，也可以到食堂门口的圈存机圈存。",
                "问：圈存机在哪里？",
                "答：每栋食堂门口各有一台，图书馆一楼大厅也有一台。",
                "问：卡里余额能退吗？",
                "答：毕业离校时可以申请退余额，需要本人带身份证办理。",
                "问：校园卡能借给别人用吗？",
                "答：不能，校园卡限本人使用，借给他人使用被发现的会暂停使用权限。",
                "问：新生什么时候领卡？",
                "答：报到当天在学院迎新点统一发放。",
                "问：刷卡没反应怎么办？",
                "答：先确认余额是否充足，再检查卡面是否折损，仍不行就到一卡通中心检测。",
                "问：校园卡有效期多久？",
                "答：在校期间长期有效，毕业当年年底统一注销。");
        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(txt, "校园卡问答");
        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.QA);
        assertThat(plan.chunks()).hasSize(8);
        String first = plan.chunks().get(0).text();
        assertThat(first).contains("校园卡常见问题").contains("问：校园卡丢了怎么办？")
                .contains("答：先在办事大厅挂失").doesNotContain("## 答");
    }

    @Test
    @DisplayName("短单元格制表符表不能被当导航删光（2026-11-30 实测 0 块的数据丢失）")
    void shortCellTabTableIsNotStrippedAsNavigation() {
        // 每行 12 字、不以句号结尾、连续 10 行 —— 恰好命中导航识别的三个条件。
        // 修复前 stripNavigation 只对 '|' 行 break，这类表被整段删掉，plan 返回 0 块。
        StringBuilder sb = new StringBuilder("值班表\n");
        for (int i = 0; i < 10; i++) {
            sb.append("部门").append(i).append("\t周一\t周二\t周三\n");
        }

        KnowledgeChunker.Plan plan = KnowledgeChunker.plan(sb.toString(), "值班表");

        assertThat(plan.docType()).isEqualTo(KnowledgeChunker.DocType.TABLE);
        assertThat(plan.chunks()).hasSize(1);
        String text = plan.chunks().get(0).text();
        assertThat(text).contains("部门0").contains("部门9");
        assertThat(text.chars().filter(ch -> ch == '\t').count()).isEqualTo(30);
    }

    // ============================================================ 用户声明形态（2026-12-02）

    @Test
    @DisplayName("强制类型覆盖自动判定：8 行「第X条」默认 LAW，强制 GENERAL 后按 GENERAL 标记")
    void forcedTypeOverridesClassification() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 8; i++) {
            sb.append("第").append(i).append("条 为规范管理，特制定本条规定内容。\n");
        }
        String text = sb.toString();

        // 先确认这段文本自动判定确实是 LAW，否则这条测试没有区分力
        assertThat(KnowledgeChunker.classify(KnowledgeChunker.prepare(text)))
                .isEqualTo(KnowledgeChunker.DocType.LAW);

        KnowledgeChunker.Plan forced =
                KnowledgeChunker.plan(text, "测试制度", KnowledgeChunker.DocType.GENERAL);

        assertThat(forced.docType()).isEqualTo(KnowledgeChunker.DocType.GENERAL);
        assertThat(forced.chunks()).isNotEmpty();
        // 每块都带 GENERAL 标记，说明走的是通用切法而非 LAW 分条
        assertThat(forced.chunks()).allSatisfy(c ->
                assertThat(c.docType()).isEqualTo(KnowledgeChunker.DocType.GENERAL));
    }

    @Test
    @DisplayName("强制类型为 null 时与不传完全一致（188 块基线不受影响）")
    void forcedNullEqualsLegacyPath() {
        String md = "# 图书馆规则\n\n## 开放时间\n\n周一至周五 8:00-22:00，周末 9:00-21:00。\n\n"
                + "## 借阅\n\n本科生可借 30 天，研究生可借 60 天，逾期每天罚款 0.1 元。\n";
        KnowledgeChunker.Plan legacy = KnowledgeChunker.plan(md, "");
        KnowledgeChunker.Plan nullForced = KnowledgeChunker.plan(md, "", (KnowledgeChunker.DocType) null);

        assertThat(nullForced.docType()).isEqualTo(legacy.docType());
        assertThat(nullForced.chunks()).hasSameSizeAs(legacy.chunks());
        for (int i = 0; i < legacy.chunks().size(); i++) {
            assertThat(nullForced.chunks().get(i).text()).isEqualTo(legacy.chunks().get(i).text());
        }
    }

    @Test
    @DisplayName("DocType.parse 宽容：大小写/空格/空值/未知值都不抛异常")
    void docTypeParseIsLenient() {
        assertThat(KnowledgeChunker.DocType.parse(null)).isNull();
        assertThat(KnowledgeChunker.DocType.parse("")).isNull();
        assertThat(KnowledgeChunker.DocType.parse("   ")).isNull();
        assertThat(KnowledgeChunker.DocType.parse("qa")).isEqualTo(KnowledgeChunker.DocType.QA);
        assertThat(KnowledgeChunker.DocType.parse(" Law ")).isEqualTo(KnowledgeChunker.DocType.LAW);
        assertThat(KnowledgeChunker.DocType.parse("UNKNOWN")).isNull();
    }

    // ============================================================ 工具

    private static String repeat(String unit, int times) {
        return unit.repeat(times);
    }

    /** 取块正文（剥掉 heading 前缀）。 */
    private static String bodyOf(KnowledgeChunker.Chunk chunk) {
        String text = chunk.text();
        String heading = chunk.heading();
        if (heading != null && !heading.isEmpty() && text.startsWith(heading)) {
            return text.substring(heading.length()).trim();
        }
        return text;
    }
}
