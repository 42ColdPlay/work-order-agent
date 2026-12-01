package com.agent.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * RAG Pipeline —— 检索增强生成核心流程。
 * <p>
 * 两条链路：
 * <pre>
 * 基线：query → Embedding → 向量检索 Top-K → 拼接上下文
 * 优化：query → HyDE 生成假设答案 → 双路召回（原问题 + 假设答案）→ 合并去重
 *             → 重排（向量分 0.7 + 关键词覆盖 0.3）→ Top-N 上下文
 * </pre>
 * 是否启用由构造参数控制，评测可以同时跑两组做 A/B 对照。
 */
@Service
public class RAGPipeline {

    private static final Logger log = LoggerFactory.getLogger(RAGPipeline.class);

    /** 重排打分权重：向量相似度为主，关键词覆盖为辅 */
    private static final double VECTOR_WEIGHT = 0.7;
    private static final double KEYWORD_WEIGHT = 0.3;

    private final VectorStoreService vectorStoreService;
    private final ChatClient hydeClient;

    private final boolean hydeEnabled;
    private final boolean rerankEnabled;
    private final int candidateK;
    private final int finalK;

    public RAGPipeline(VectorStoreService vectorStoreService,
                       ChatModel chatModel,
                       @Value("${rag.hyde-enabled:false}") boolean hydeEnabled,
                       @Value("${rag.rerank-enabled:false}") boolean rerankEnabled,
                       @Value("${rag.candidate-top-k:5}") int candidateK,
                       @Value("${rag.final-top-k:3}") int finalK) {
        this.vectorStoreService = vectorStoreService;
        // HyDE 用独立的 ChatClient：不挂记忆/日志 Advisor，避免干扰主对话链路
        this.hydeClient = ChatClient.builder(chatModel).build();
        this.hydeEnabled = hydeEnabled;
        this.rerankEnabled = rerankEnabled;
        this.candidateK = candidateK;
        this.finalK = finalK;
    }

    /**
     * 按配置文件中的默认策略检索。
     */
    public String retrieve(String query) {
        return retrieve(query, new RetrievalOptions(hydeEnabled, rerankEnabled, candidateK, finalK));
    }

    /**
     * 按指定策略检索，供评测做 A/B 对照。
     */
    public String retrieve(String query, RetrievalOptions options) {
        return formatContext(retrieveDocuments(query, options));
    }

    /**
     * 返回检索命中的原始文档，供评测判断 Top-1 命中。
     */
    public List<Document> retrieveDocuments(String query, RetrievalOptions options) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        long start = System.currentTimeMillis();
        List<Document> candidates = retrieveCandidates(query, options);

        if (candidates.isEmpty()) {
            log.debug("RAG 未检索到相关内容: query=\"{}\"", query);
            return List.of();
        }

        List<Document> selected = options.rerank()
                ? rerank(query, candidates, options.finalK())
                : candidates.stream().limit(options.finalK()).toList();

        log.info("RAG 检索完成: query=\"{}\", hyde={}, rerank={}, 候选 {} 条 → 注入 {} 条, 耗时 {}ms",
                query, options.hyde(), options.rerank(), candidates.size(), selected.size(),
                System.currentTimeMillis() - start);
        return selected;
    }

    /**
     * 把文档拼成带来源标注的上下文。
     */
    public String formatContext(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return "";
        }
        return documents.stream()
                .map(doc -> String.format("【来源: %s】%n%s",
                        doc.getMetadata().getOrDefault("source", "未知"),
                        doc.getText()))
                .collect(Collectors.joining("\n\n---\n\n"));
    }

    // ------------------------------------------------------------

    private List<Document> retrieveCandidates(String query, RetrievalOptions options) {
        if (!options.hyde()) {
            return vectorStoreService.search(query, options.candidateK());
        }

        String hypothetical = generateHypotheticalAnswer(query);
        List<Document> byOriginal = vectorStoreService.search(query, options.candidateK());
        List<Document> byHypothetical = vectorStoreService.search(hypothetical, options.candidateK());
        return mergeById(byOriginal, byHypothetical);
    }

    /**
     * HyDE：让模型写一段"假设的规范答案"，用它的措辞去检索。
     * <p>
     * 原理是文档和问题的语言分布不一致（问题口语化、文档书面化），
     * 假设答案的用词更接近文档，能补上 query 与 document 之间的语义鸿沟。
     */
    private String generateHypotheticalAnswer(String query) {
        try {
            String answer = hydeClient.prompt()
                    .system("""
                            你是企业 IT 运维规范文档的撰写者。
                            请针对用户的问题，写一段 120 字以内的假设性解答。
                            要求：使用内部规范文档常见的书面措辞（如"响应时间""审批""会签"），
                            不需要保证事实正确，只求用词接近文档语言。
                            """)
                    .user(query)
                    .call()
                    .content();
            if (answer == null || answer.isBlank()) {
                return query;
            }
            log.debug("HyDE 假设答案: {}", answer);
            return answer;
        } catch (Exception e) {
            // HyDE 只是为了提升召回，失败就退回原始 query，不能影响主流程
            log.warn("HyDE 生成失败，退回原始 query: {}", e.getMessage());
            return query;
        }
    }

    /**
     * 合并双路召回结果：按文档 ID 去重，保留相似度更高的一条。
     */
    private List<Document> mergeById(List<Document> first, List<Document> second) {
        Map<String, Document> merged = new LinkedHashMap<>();
        List<Document> all = new ArrayList<>(first);
        all.addAll(second);
        for (Document doc : all) {
            merged.merge(doc.getId(), doc, (a, b) -> scoreOf(a) >= scoreOf(b) ? a : b);
        }
        return new ArrayList<>(merged.values());
    }

    /**
     * 轻量重排：向量分 + 关键词覆盖率，不引入额外的交叉编码器模型。
     * <p>
     * 之所以加关键词这一路：向量分对"专有名词/数字"不敏感，
     * 比如问"P0 响应时间"，向量可能把"P1 响应时间"排前面，
     * 而关键词覆盖率能把包含 P0 的片段顶上来。
     */
    private List<Document> rerank(String query, List<Document> candidates, int topN) {
        return candidates.stream()
                .sorted((a, b) -> Double.compare(score(query, b), score(query, a)))
                .limit(topN)
                .toList();
    }

    private double score(String query, Document doc) {
        double vector = scoreOf(doc);
        double keyword = keywordCoverage(query, doc.getText());
        return VECTOR_WEIGHT * vector + KEYWORD_WEIGHT * keyword;
    }

    private double scoreOf(Document doc) {
        Double score = doc.getScore();
        return score == null ? 0.0 : score;
    }

    /**
     * 关键词覆盖率：query 的字符二元组有多少比例出现在文档里。
     * <p>
     * 中文没有空格，按词切分需要分词器；用字符二元组是免依赖的近似方案，
     * 对"P0""响应时间"这类短语已经够用。分母用 query 的二元组数（覆盖率），
     * 而不是并集（Jaccard），避免长文档把分数稀释掉。
     */
    double keywordCoverage(String query, String text) {
        Set<String> queryGrams = bigrams(normalize(query));
        if (queryGrams.isEmpty()) {
            return 0.0;
        }
        Set<String> textGrams = bigrams(normalize(text));
        long hit = queryGrams.stream().filter(textGrams::contains).count();
        return (double) hit / queryGrams.size();
    }

    private Set<String> bigrams(String text) {
        if (text.length() < 2) {
            return text.isEmpty() ? Set.of() : Set.of(text);
        }
        Set<String> grams = new java.util.HashSet<>();
        for (int i = 0; i + 1 < text.length(); i++) {
            grams.add(text.substring(i, i + 2));
        }
        return grams;
    }

    private String normalize(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。；：？！、“”‘’（）《》【】…—]", "");
    }
}
