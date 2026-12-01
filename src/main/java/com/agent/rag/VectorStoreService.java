package com.agent.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 向量库操作服务。
 * <p>
 * 封装 VectorStore 的读写操作：
 * - 写入：将 Chunk 转为向量存入 Chroma
 * - 查询：将问题转为向量，在 Chroma 中检索 Top-K 相似文档
 * <p>
 * <b>为什么要带命名空间过滤：</b>Chroma 里同时存在知识库切片（work-order-sop）
 * 和长期记忆（user-memory:xxx）。不加过滤时，用户问"我的待办"可能召回自己的记忆条目，
 * 既污染上下文，也把私有记忆混进了本该公共的知识检索。
 */
@Service
public class VectorStoreService {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreService.class);

    private final VectorStore vectorStore;
    private final double similarityThreshold;
    private final String namespace;

    public VectorStoreService(VectorStore vectorStore,
                              @Value("${rag.similarity-threshold:0.5}") double similarityThreshold,
                              @Value("${rag.namespace:work-order-sop}") String namespace) {
        this.vectorStore = vectorStore;
        this.similarityThreshold = similarityThreshold;
        this.namespace = namespace;
    }

    /**
     * 将文档切片存入向量库。
     *
     * @param documents 文档切片列表
     * @param namespace 命名空间（用于区分不同知识库）
     */
    public void store(List<Document> documents, String namespace) {
        documents.forEach(doc -> doc.getMetadata().put("namespace", namespace));
        vectorStore.add(documents);
        log.info("已存入 {} 个文档切片到命名空间 [{}]", documents.size(), namespace);
    }

    /**
     * 检索与查询最相似的 Top-K 文档（限定当前知识库命名空间）。
     *
     * @param query 用户问题
     * @param topK  返回数量
     * @return 相似文档列表
     */
    public List<Document> search(String query, int topK) {
        Filter.Expression filter = new FilterExpressionBuilder().eq("namespace", namespace).build();

        SearchRequest request = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(similarityThreshold)
                .filterExpression(filter)
                .build();

        List<Document> results = vectorStore.similaritySearch(request);
        log.debug("向量检索: query=\"{}\", topK={}, 命中={} 条", query, topK, results.size());
        return results;
    }

    public String getNamespace() {
        return namespace;
    }

    /**
     * 删除命名空间下的所有文档（用于重新索引）。
     */
    public void deleteByNamespace(String namespace) {
        Filter.Expression filter = new FilterExpressionBuilder().eq("namespace", namespace).build();
        vectorStore.delete(filter);
        log.info("已清除命名空间 [{}] 下的所有文档", namespace);
    }
}
