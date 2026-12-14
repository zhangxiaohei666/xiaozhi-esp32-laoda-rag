package com.xiaozhi.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * AUTO vs OVERLAP 的真实差异实测（2026-12-13 临时对照，用真实校园资料）。
 *
 * <p>目的：回答"OVERLAP 是不是能减少块数、为什么不做默认"。
 * 用库内真实 md 文件，两种切法各跑一遍，输出块数与平均块长。
 *
 * <p>只打印不 assert —— 目的是观测，不是回归。
 */
class OverlapVsAutoComparisonTest {

    private static final Path DOC_DIR = Path.of("D:\\xiaozhi1.5\\.run\\knowledge");

    @Test
    @DisplayName("真实资料：AUTO 与 OVERLAP 的块数差异")
    void compareChunkCounts() throws IOException {
        if (!Files.isDirectory(DOC_DIR)) {
            System.out.println("[SKIP] 文档目录不存在: " + DOC_DIR);
            return;
        }
        List<Path> files;
        try (Stream<Path> s = Files.walk(DOC_DIR)) {
            files = s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase();
                        return n.endsWith(".md") || n.endsWith(".txt");
                    })
                    .sorted()
                    .toList();
        }

        System.out.println("=== AUTO vs OVERLAP 实测 ===");
        System.out.printf("%-58s %6s %6s %6s %8s %8s%n",
                "文档", "AUTO", "OVERLAP", "差值", "AUTO长", "OVL长");

        int totalAuto = 0, totalOverlap = 0, changed = 0;
        long autoChars = 0, ovlChars = 0;

        for (Path p : files) {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                continue;
            }
            String title = p.getFileName().toString();

            KnowledgeChunker.Plan auto = KnowledgeChunker.plan(text, title);
            KnowledgeChunker.Plan ovl = KnowledgeChunker.plan(text, title, ChunkConfig.OVERLAP);

            int na = auto.chunks().size();
            int no = ovl.chunks().size();
            int lenA = avgLen(auto.chunks());
            int lenO = avgLen(ovl.chunks());

            totalAuto += na;
            totalOverlap += no;
            autoChars += sumLen(auto.chunks());
            ovlChars += sumLen(ovl.chunks());
            if (na != no) {
                changed++;
            }

            String name = p.getFileName().toString();
            if (name.length() > 56) {
                name = name.substring(0, 54) + "..";
            }
            System.out.printf("%-58s %6d %7d %6d %8d %8d%n", name, na, no, no - na, lenA, lenO);
        }

        System.out.println();
        System.out.println("=== 汇总 ===");
        System.out.println("文档数          : " + files.size());
        System.out.println("AUTO 总块数     : " + totalAuto);
        System.out.println("OVERLAP 总块数  : " + totalOverlap);
        System.out.printf("块数变化        : %+d （%+.1f%%）%n",
                totalOverlap - totalAuto,
                totalAuto == 0 ? 0.0 : (totalOverlap - totalAuto) * 100.0 / totalAuto);
        System.out.println("块数有变化的文档: " + changed + " / " + files.size());
        System.out.printf("AUTO 总字符     : %d%n", autoChars);
        System.out.printf("OVERLAP 总字符  : %d （%+.1f%%）%n",
                ovlChars,
                autoChars == 0 ? 0.0 : (ovlChars - autoChars) * 100.0 / autoChars);
    }

    private static int avgLen(List<KnowledgeChunker.Chunk> chunks) {
        if (chunks.isEmpty()) {
            return 0;
        }
        return (int) (sumLen(chunks) / chunks.size());
    }

    private static long sumLen(List<KnowledgeChunker.Chunk> chunks) {
        long n = 0;
        for (KnowledgeChunker.Chunk c : chunks) {
            n += c.text().length();
        }
        return n;
    }
}
