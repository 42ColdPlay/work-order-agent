package com.agent.rag;

/**
 * 检索策略参数。
 * <p>
 * 把"用不用 HyDE / 用不用重排 / 取多少条"显式化，目的是让评测能在同一进程内
 * 跑基线组和优化组，而不是靠改配置文件再重启。
 *
 * @param hyde      是否启用 HyDE（LLM 生成假设答案后检索）
 * @param rerank    是否启用重排序
 * @param candidateK 召回候选数（重排前的池子大小）
 * @param finalK     最终注入上下文的条数
 */
public record RetrievalOptions(boolean hyde, boolean rerank, int candidateK, int finalK) {

    /** 基线：纯向量检索 */
    public static RetrievalOptions baseline() {
        return new RetrievalOptions(false, false, 5, 3);
    }

    /** 优化：HyDE 双路召回 + 重排 */
    public static RetrievalOptions enhanced() {
        return new RetrievalOptions(true, true, 5, 3);
    }
}
