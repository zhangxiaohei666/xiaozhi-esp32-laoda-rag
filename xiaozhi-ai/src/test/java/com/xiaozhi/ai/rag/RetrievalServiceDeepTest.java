package com.xiaozhi.ai.rag;

import com.xiaozhi.common.config.RagProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 钉住深度检索（searchDeep）的四条行为契约 —— 与 {@link RetrievalServiceRerankTest} 同风格，
 * 但针对的是 {@code deep.*} 这套独立参数。
 *
 * <ol>
 *   <li><b>请求形状</b>：0.35@20，而不是常规的 0.50@10；</li>
 *   <li><b>没有 0.50 拒答门</b>：候选 0.42 / 0.38 也照样往下走（否则 deep 永远是空）；</li>
 *   <li><b>必过重排</b>：全局 {@code xiaozhi.rag.rerank.enabled=false} 时仍调 {@code rerankRequired}；</li>
 *   <li><b>重排失败降级</b>：原序取 top-k，不收紧到 0.50（收紧就等于把 deep 打回常规检索）。</li>
 * </ol>
 */
class RetrievalServiceDeepTest {

    private static Document hit(String docId, double score, String marker) {
        return Document.builder()
                .text(marker + "-" + docId)
                .metadata(new HashMap<>(Map.of("doc_id", docId, "title", "t" + docId,
                        "heading", "", "source", "s.md")))
                .score(score)
                .build();
    }

    private static RetrievalService service(RagProperties properties, List<Document> recall,
                                            RagRerankService rerank, AtomicReference<SearchRequest> captured) {
        QdrantRagService rag = mock(QdrantRagService.class);
        VectorStore store = mock(VectorStore.class);
        when(rag.isEnabled()).thenReturn(true);
        when(rag.vectorStore()).thenReturn(store);
        when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return recall;
        });
        return new RetrievalService(rag, properties, null, rerank);
    }

    @Test
    @DisplayName("请求形状：0.35@20（deep 参数），不是常规的 0.50@10")
    void deepRequestShape() {
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        List<Document> recall = List.of(hit("2", 0.62, "开馆"));
        when(rerank.rerankRequired(any(), anyList())).thenReturn(recall);
        RetrievalService service = service(new RagProperties(), recall, rerank, captured);

        service.searchDeep("图书馆办借书证要带什么", 1);

        assertThat(captured.get().getTopK()).isEqualTo(20);
        assertThat(captured.get().getSimilarityThreshold()).isEqualTo(0.35);
    }

    @Test
    @DisplayName("没有 0.50 拒答门：0.42 / 0.38 的候选照样进入结果（deep 的触发前提就是常规全低分）")
    void noRefusalGate() {
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        List<Document> recall = List.of(hit("5", 0.42, "低分A"), hit("7", 0.38, "低分B"));
        when(rerank.rerankRequired(any(), anyList())).thenReturn(recall);
        RetrievalService service = service(new RagProperties(), recall, rerank, captured);

        List<Document> result = service.searchDeep("图书馆办证", 1);

        assertThat(result).hasSize(2);
        assertThat(result)
                .extracting(d -> d.getMetadata().get("doc_id"))
                .containsExactly("5", "7");
    }

    @Test
    @DisplayName("必过重排：全局 rerank 关着，deep 仍然调 rerankRequired，顺序以精排为准")
    void rerankRequiredEvenWhenGlobalOff() {
        RagProperties properties = new RagProperties();
        properties.getRerank().setEnabled(false);   // 全局关：常规检索不走重排
        properties.getDeep().setTopK(2);
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        List<Document> recall = List.of(hit("5", 0.70, "a"), hit("2", 0.66, "b"), hit("3", 0.64, "c"));
        when(rerank.rerankRequired(any(), anyList()))
                .thenReturn(List.of(recall.get(2), recall.get(0), recall.get(1)));
        RetrievalService service = service(properties, recall, rerank, captured);

        List<Document> result = service.searchDeep("图书馆办证", 1);

        verify(rerank).rerankRequired(any(), anyList());
        verify(rerank, never()).rerank(any(), anyList());
        assertThat(result)
                .extracting(d -> d.getMetadata().get("doc_id"))
                .containsExactly("3", "5");
    }

    @Test
    @DisplayName("重排失败降级：原序取 top-k，不按 0.50 重过滤")
    void rerankFailureKeepsRecallOrder() {
        RagProperties properties = new RagProperties();
        properties.getDeep().setTopK(2);
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        when(rerank.rerankRequired(any(), anyList())).thenReturn(null);
        List<Document> recall = List.of(
                hit("5", 0.44, "a"), hit("5", 0.41, "b"), hit("2", 0.38, "c"));
        RetrievalService service = service(properties, recall, rerank, captured);

        List<Document> result = service.searchDeep("图书馆办证", 1);

        // 原序 + 每篇 ≤2 + topK=2：a(5) b(5)；c 因 topK 截断
        assertThat(result)
                .extracting(d -> d.getMetadata().get("doc_id"))
                .containsExactly("5", "5");
        assertThat(result.get(0).getMetadata()).doesNotContainKey(RagRerankService.METADATA_RERANK_SCORE);
    }

    @Test
    @DisplayName("召回条数可配：改 recall-k/top-k 立刻反映到请求与截取")
    void deepParamsAreConfigurable() {
        RagProperties properties = new RagProperties();
        properties.getDeep().setRecallK(8);
        properties.getDeep().setRecallThreshold(0.30);
        properties.getDeep().setTopK(1);
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        List<Document> recall = List.of(hit("5", 0.55, "a"), hit("2", 0.51, "b"));
        when(rerank.rerankRequired(any(), anyList())).thenReturn(recall);
        RetrievalService service = service(properties, recall, rerank, captured);

        List<Document> result = service.searchDeep("图书馆办证", 1);

        assertThat(captured.get().getTopK()).isEqualTo(8);
        assertThat(captured.get().getSimilarityThreshold()).isEqualTo(0.30);
        assertThat(result).hasSize(1);
    }

    @Test
    @DisplayName("向量库返空：直接空结果，不调重排")
    void emptyRecallSkipsRerank() {
        AtomicReference<SearchRequest> captured = new AtomicReference<>();
        RagRerankService rerank = mock(RagRerankService.class);
        RetrievalService service = service(new RagProperties(), List.of(), rerank, captured);

        assertThat(service.searchDeep("图书馆办证", 1)).isEmpty();
        verify(rerank, never()).rerankRequired(any(), anyList());
    }
}
