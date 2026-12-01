package com.agent.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 评测用例。
 * <p>
 * 四类：
 * <ul>
 *   <li>{@code knowledge} —— 知识库能回答的问题，看检索与回答是否命中关键词</li>
 *   <li>{@code refuse} —— 知识库无依据，看是否如实拒答</li>
 *   <li>{@code tool} —— 看模型是否选对工具</li>
 *   <li>{@code multi_turn} —— 多轮指代，看第二轮是否正确承接</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class EvalCase {

    public String id;
    public String type;
    public String question;
    public List<String> expectedKeywords = List.of();
    public String expectedTool;
    public List<String> turns;

    public boolean isKnowledge() {
        return "knowledge".equals(type);
    }

    public boolean isRefuse() {
        return "refuse".equals(type);
    }

    public boolean isTool() {
        return "tool".equals(type);
    }

    public boolean isMultiTurn() {
        return "multi_turn".equals(type);
    }
}
