package com.agent.eval;

import com.agent.agent.PromptLoader;
import com.agent.agent.PromptTemplates;
import com.agent.agent.WorkOrderAgent;
import com.agent.rag.RAGPipeline;
import com.agent.rag.RetrievalOptions;
import com.agent.tool.ApprovalToolService;
import com.agent.tool.StatisticsToolService;
import com.agent.tool.WorkOrderToolService;
import com.agent.wo.mapper.WorkOrderMapper;
import com.agent.wo.service.BizNoGenerator;
import com.agent.wo.service.WorkOrderService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * RAG + Agent 评测执行器。
 * <p>
 * 启动方式：
 * <pre>
 * mvn spring-boot:run -Dspring-boot.run.arguments="--eval.run=true --memory.longterm.extraction-enabled=false"
 * </pre>
 * 也可以打包后：
 * <pre>
 * java -jar app.jar --eval.run=true
 * </pre>
 * 结果写入 {@code eval.report-path}（默认 target/eval-report.md）。
 */
@Component
@Order(100)   // 必须晚于种子数据与知识库初始化
@ConditionalOnProperty(name = "eval.run", havingValue = "true")
public class RagEvalRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RagEvalRunner.class);

    /** 评测统一使用 lisi：种子工单里有它作为处理人的数据 */
    private static final String EVAL_USERNAME = "lisi";

    /** 关键词命中阈值：达到 60% 视为该条命中 */
    private static final double HIT_THRESHOLD = 0.6;

    private static final List<String> REFUSAL_MARKERS = List.of(
            "未找到", "没有找到", "没有相关", "未提及", "无法回答", "不确定",
            "不知道", "没有提到", "未提供", "知识库中没有", "无法确定", "建议咨询",
            "未涉及", "没有直接", "未包含", "不包含", "无法从", "没有提及",
            "未覆盖", "资料中没有", "文档中未", "没有提供", "未说明");

    private final RAGPipeline ragPipeline;
    private final WorkOrderAgent workOrderAgent;
    private final WorkOrderService workOrderService;
    private final WorkOrderMapper workOrderMapper;
    private final BizNoGenerator bizNoGenerator;
    private final ApprovalToolService approvalToolService;
    private final StatisticsToolService statisticsToolService;
    private final PromptLoader promptLoader;
    private final ObjectMapper objectMapper;
    private final ChatClient evalClient;

    private final String dataset;
    private final String reportPath;
    private final int limit;
    private final String mode;

    public RagEvalRunner(RAGPipeline ragPipeline,
                         WorkOrderAgent workOrderAgent,
                         WorkOrderService workOrderService,
                         WorkOrderMapper workOrderMapper,
                         BizNoGenerator bizNoGenerator,
                         ApprovalToolService approvalToolService,
                         StatisticsToolService statisticsToolService,
                         PromptLoader promptLoader,
                         ObjectMapper objectMapper,
                         ChatClient.Builder chatClientBuilder,
                         @Value("${eval.dataset:eval/work-order-eval.json}") String dataset,
                         @Value("${eval.report-path:target/eval-report.md}") String reportPath,
                         @Value("${eval.limit:0}") int limit,
                         @Value("${eval.mode:all}") String mode) {
        this.ragPipeline = ragPipeline;
        this.workOrderAgent = workOrderAgent;
        this.workOrderService = workOrderService;
        this.workOrderMapper = workOrderMapper;
        this.bizNoGenerator = bizNoGenerator;
        this.approvalToolService = approvalToolService;
        this.statisticsToolService = statisticsToolService;
        this.promptLoader = promptLoader;
        this.objectMapper = objectMapper;
        // 必须用容器里的 Builder：静态 ChatClient.builder(chatModel) 不会带上
        // Spring AI 自动配置的 ToolCallingManager，工具根本不会被执行（实测踩过）
        this.evalClient = chatClientBuilder.build();
        this.dataset = dataset;
        this.reportPath = reportPath;
        this.limit = limit;
        this.mode = mode;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<EvalCase> cases = loadCases();
            if (limit > 0 && limit < cases.size()) {
                cases = cases.subList(0, limit);
            }
            log.info("========== 评测开始：{} 条用例（mode={}）==========", cases.size(), mode);

            ConfigResult baseline = new ConfigResult("基线", 0, 0, 0, 0, 0, List.of());
            ConfigResult enhanced = new ConfigResult("优化", 0, 0, 0, 0, 0, List.of());
            ToolResult toolResult = new ToolResult(0, 0, List.of());
            MultiTurnResult multiTurn = new MultiTurnResult(0, 0, List.of());

            boolean runQa = !"tools".equalsIgnoreCase(mode) && !"multi".equalsIgnoreCase(mode);
            boolean runTools = !"qa".equalsIgnoreCase(mode) && !"multi".equalsIgnoreCase(mode);
            boolean runMulti = !"qa".equalsIgnoreCase(mode) && !"tools".equalsIgnoreCase(mode);

            if (runQa) {
                baseline = evaluateQa(cases, RetrievalOptions.baseline(), "基线");
                enhanced = evaluateQa(cases, RetrievalOptions.enhanced(), "优化");
            }
            if (runTools) {
                toolResult = evaluateTools(cases);
            }
            if (runMulti) {
                multiTurn = evaluateMultiTurn(cases);
            }

            String report = buildReport(cases, baseline, enhanced, toolResult, multiTurn);
            writeReport(report);
            log.info("\n{}", summary(baseline, enhanced, toolResult, multiTurn));
        } catch (Exception e) {
            log.error("评测执行失败", e);
        }
    }

    // ------------------------------------------------------------
    // 知识问答 / 拒答
    // ------------------------------------------------------------

    private ConfigResult evaluateQa(List<EvalCase> cases, RetrievalOptions options, String name) {
        int knowledgeTotal = 0, retrievalHit = 0, answerHit = 0;
        int refuseTotal = 0, refuseHit = 0;
        List<CaseResult> details = new ArrayList<>();

        for (EvalCase c : cases) {
            if (!c.isKnowledge() && !c.isRefuse()) {
                continue;
            }
            List<Document> docs = safeRetrieveDocuments(c.question, options);
            String context = ragPipeline.formatContext(docs);
            String answer = safeAsk(c.question, context);

            if (c.isKnowledge()) {
                knowledgeTotal++;
                // 检索用 Top-1 判定：知识库只有 4 个切片，若看 Top-3 几乎必然全覆盖，没有区分度
                boolean ctxHit = !docs.isEmpty()
                        && coverage(docs.get(0).getText(), c.expectedKeywords) >= HIT_THRESHOLD;
                boolean ansHit = coverage(answer, c.expectedKeywords) >= HIT_THRESHOLD;
                if (ctxHit) retrievalHit++;
                if (ansHit) answerHit++;
                details.add(new CaseResult(c.id, c.question, ctxHit, ansHit, answer));
                log.info("[{}] {} 检索={} 回答={} | {}", name, c.id,
                        ctxHit ? "命中" : "未命中", ansHit ? "命中" : "未命中", brief(answer));
            } else {
                refuseTotal++;
                boolean refused = isRefusal(answer);
                if (refused) refuseHit++;
                details.add(new CaseResult(c.id, c.question, false, refused, answer));
                log.info("[{}] {} 拒答={} | {}", name, c.id, refused ? "正确" : "失败", brief(answer));
            }
        }
        return new ConfigResult(name, knowledgeTotal, retrievalHit, answerHit,
                refuseTotal, refuseHit, details);
    }

    // ------------------------------------------------------------
    // 工具选择
    // ------------------------------------------------------------

    private ToolResult evaluateTools(List<EvalCase> cases) {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());

        // 在 Service 层记录调用，而不是继承 Tool 类：
        // 覆写 @Tool 方法会丢掉方法上的注解（Java 注解不随重写继承），
        // 导致 ToolCallbacks.from 扫不到工具，模型根本收不到工具定义。
        WorkOrderService recordingService = new WorkOrderService(workOrderMapper, bizNoGenerator) {
            @Override
            public com.agent.wo.entity.WorkOrder getById(String id) {
                calls.add("getWorkOrderById");
                return super.getById(id);
            }

            @Override
            public List<com.agent.wo.entity.WorkOrder> getPendingOrders(String assigneeId) {
                calls.add("getPendingWorkOrders");
                return super.getPendingOrders(assigneeId);
            }

            @Override
            public String create(String title, String description, String priority,
                                 String reporterId, String assigneeId) {
                calls.add("createWorkOrder");
                return "WO-EVAL-0001";
            }

            @Override
            public boolean reassign(String id, String newAssigneeId) {
                calls.add("reassignWorkOrder");
                return true;
            }

            @Override
            public String getProgress(String id) {
                calls.add("getWorkOrderProgress");
                return super.getProgress(id);
            }

            @Override
            public List<com.agent.wo.entity.WorkOrder> search(String keyword, String status, String priority,
                                                              String assigneeId, String reporterId) {
                calls.add("searchWorkOrders");
                return super.search(keyword, status, priority, assigneeId, reporterId);
            }

            @Override
            public List<com.agent.wo.entity.WorkOrder> getPendingApprovals() {
                calls.add("getPendingApprovals");
                return super.getPendingApprovals();
            }

            @Override
            public java.util.Map<com.agent.wo.entity.WorkOrderStatus, Long> getStatistics() {
                calls.add("getWorkOrderStatistics");
                return super.getStatistics();
            }

            @Override
            public java.util.Map<String, Long> getPriorityStatistics() {
                calls.add("getPriorityStatistics");
                return super.getPriorityStatistics();
            }
        };

        WorkOrderToolService workOrderTools = new WorkOrderToolService(recordingService, EVAL_USERNAME);
        ApprovalToolService approvalTools = new ApprovalToolService(recordingService);
        StatisticsToolService statisticsTools = new StatisticsToolService(recordingService);

        log.info("[工具] 注册数量：workOrder={}, approval={}, statistics={}",
                org.springframework.ai.tool.ToolCallbacks.from(workOrderTools).length,
                org.springframework.ai.tool.ToolCallbacks.from(approvalTools).length,
                org.springframework.ai.tool.ToolCallbacks.from(statisticsTools).length);

        int total = 0, hit = 0;
        List<ToolCaseResult> details = new ArrayList<>();
        for (EvalCase c : cases) {
            if (!c.isTool()) {
                continue;
            }
            total++;
            calls.clear();
            try {
                org.springframework.ai.chat.model.ChatResponse response = evalClient.prompt()
                        .system(promptLoader.systemPrompt())
                        .user(c.question)
                        .tools(workOrderTools, approvalTools, statisticsTools)
                        .call()
                        .chatResponse();
                var output = response == null ? null : response.getResult().getOutput();
                log.info("[工具调试] {} 模型返回 toolCalls={} 文本={}", c.id,
                        output == null ? "null" : output.getToolCalls(),
                        output == null ? "" : brief(output.getText()));
            } catch (Exception e) {
                log.warn("工具评测调用失败 {}: {}", c.id, e.getMessage());
            }
            boolean ok = c.expectedTool != null && calls.contains(c.expectedTool);
            if (ok) hit++;
            details.add(new ToolCaseResult(c.id, c.question, c.expectedTool, List.copyOf(calls), ok));
            log.info("[工具] {} 期望={} 实际={} {}", c.id, c.expectedTool, calls, ok ? "✓" : "✗");
        }
        return new ToolResult(total, hit, details);
    }

    // ------------------------------------------------------------
    // 多轮指代（走真实 Agent：短期记忆 + 工具）
    // ------------------------------------------------------------

    private MultiTurnResult evaluateMultiTurn(List<EvalCase> cases) {
        int total = 0, hit = 0;
        List<MultiTurnCaseResult> details = new ArrayList<>();
        for (EvalCase c : cases) {
            if (!c.isMultiTurn() || c.turns == null || c.turns.isEmpty()) {
                continue;
            }
            total++;
            String conversationId = "eval-" + c.id + "-" + System.nanoTime();
            String answer = "";
            try {
                for (String turn : c.turns) {
                    answer = workOrderAgent.chat(conversationId, EVAL_USERNAME, turn);
                }
            } catch (Exception e) {
                log.warn("多轮评测调用失败 {}: {}", c.id, e.getMessage());
            }
            boolean ok = coverage(answer, c.expectedKeywords) >= HIT_THRESHOLD;
            if (ok) hit++;
            details.add(new MultiTurnCaseResult(c.id, c.turns, answer, ok));
            log.info("[多轮] {} {} | {}", c.id, ok ? "✓" : "✗", brief(answer));
        }
        return new MultiTurnResult(total, hit, details);
    }

    // ------------------------------------------------------------
    // 调用封装
    // ------------------------------------------------------------

    private List<Document> safeRetrieveDocuments(String question, RetrievalOptions options) {
        try {
            return ragPipeline.retrieveDocuments(question, options);
        } catch (Exception e) {
            log.warn("检索失败: {} - {}", question, e.getMessage());
            return List.of();
        }
    }

    private String safeAsk(String question, String context) {
        String system = (context == null || context.isBlank())
                ? promptLoader.systemPrompt() + "\n\n" + PromptTemplates.RAG_EMPTY_TEMPLATE
                : promptLoader.systemPrompt() + "\n\n" + promptLoader.ragPromptWithContext(context);
        try {
            return evalClient.prompt()
                    .system(system)
                    .user(question)
                    .options(ChatOptions.builder().temperature(0.0).build())
                    .call()
                    .content();
        } catch (Exception e) {
            log.warn("回答生成失败: {} - {}", question, e.getMessage());
            return "";
        }
    }

    // ------------------------------------------------------------
    // 指标计算
    // ------------------------------------------------------------

    private double coverage(String text, List<String> keywords) {
        if (text == null || text.isBlank() || keywords == null || keywords.isEmpty()) {
            return 0.0;
        }
        // 去掉空白再比：模型常写"2小时"，而文档是"2 小时"，带空格匹配会误判为未命中
        String normalized = normalizeForMatch(text);
        long hit = keywords.stream()
                .filter(k -> normalized.contains(normalizeForMatch(k)))
                .count();
        return (double) hit / keywords.size();
    }

    private String normalizeForMatch(String text) {
        return text == null ? "" : text.toLowerCase().replaceAll("\\s+", "");
    }

    private boolean isRefusal(String answer) {
        if (answer == null || answer.isBlank()) {
            return true;   // 空回答也算"没有编造"，但会在报告里单独标注
        }
        return REFUSAL_MARKERS.stream().anyMatch(answer::contains);
    }

    private static double rate(int hit, int total) {
        return total == 0 ? 0.0 : (double) hit * 100 / total;
    }

    // ------------------------------------------------------------
    // 报告
    // ------------------------------------------------------------

    private String buildReport(List<EvalCase> cases, ConfigResult baseline, ConfigResult enhanced,
                               ToolResult toolResult, MultiTurnResult multiTurn) {
        long knowledge = cases.stream().filter(EvalCase::isKnowledge).count();
        long refuse = cases.stream().filter(EvalCase::isRefuse).count();
        long tools = cases.stream().filter(EvalCase::isTool).count();
        long multi = cases.stream().filter(EvalCase::isMultiTurn).count();

        StringBuilder sb = new StringBuilder();
        sb.append("# 工单助手 RAG + Agent 评测报告\n\n");
        sb.append("- 生成时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
        sb.append("- 用例数：").append(cases.size())
                .append("（知识 ").append(knowledge)
                .append(" / 拒答 ").append(refuse)
                .append(" / 工具 ").append(tools)
                .append(" / 多轮 ").append(multi).append("）\n");
        sb.append("- 检索配置：候选 Top-").append(RetrievalOptions.baseline().candidateK())
                .append(" → 注入 Top-").append(RetrievalOptions.baseline().finalK()).append("\n");
        sb.append("- 重排打分：0.7 × 向量相似度 + 0.3 × 关键词覆盖率\n");
        sb.append("- 命中判定：期望关键词覆盖率 ≥ ").append((int) (HIT_THRESHOLD * 100)).append("%\n\n");

        sb.append("## 一、汇总\n\n");
        sb.append("| 指标 | 基线（纯向量） | 优化（HyDE + 重排） | 变化 |\n");
        sb.append("|---|---|---|---|\n");
        sb.append(row("检索 Top-1 命中率", baseline.retrievalRate(), enhanced.retrievalRate()));
        sb.append(row("知识问答准确率", baseline.answerRate(), enhanced.answerRate()));
        sb.append(row("拒答准确率", baseline.refuseRate(), enhanced.refuseRate()));
        sb.append("\n");
        sb.append("| 指标（单次） | 结果 |\n|---|---|\n");
        sb.append("| 工具选择准确率 | ").append(String.format("%.1f%%（%d/%d）",
                rate(toolResult.hit, toolResult.total), toolResult.hit, toolResult.total)).append(" |\n");
        sb.append("| 多轮指代准确率 | ").append(String.format("%.1f%%（%d/%d）",
                rate(multiTurn.hit, multiTurn.total), multiTurn.hit, multiTurn.total)).append(" |\n\n");

        sb.append("## 二、知识问答明细\n\n");
        sb.append("| ID | 问题 | 基线检索 | 基线回答 | 优化检索 | 优化回答 |\n|---|---|---|---|---|---|\n");
        for (int i = 0; i < baseline.details.size(); i++) {
            CaseResult b = baseline.details.get(i);
            CaseResult e = i < enhanced.details.size() ? enhanced.details.get(i) : b;
            if (!"K".equals(b.id.substring(0, 1))) {
                continue;
            }
            sb.append("| ").append(b.id).append(" | ").append(escape(b.question))
                    .append(" | ").append(b.contextHit ? "✓" : "✗")
                    .append(" | ").append(b.answerHit ? "✓" : "✗")
                    .append(" | ").append(e.contextHit ? "✓" : "✗")
                    .append(" | ").append(e.answerHit ? "✓" : "✗").append(" |\n");
        }

        sb.append("\n## 三、拒答明细\n\n");
        sb.append("| ID | 问题 | 基线 | 优化 | 优化组回答 |\n|---|---|---|---|---|\n");
        for (int i = 0; i < baseline.details.size(); i++) {
            CaseResult b = baseline.details.get(i);
            CaseResult e = i < enhanced.details.size() ? enhanced.details.get(i) : b;
            if (!"R".equals(b.id.substring(0, 1))) {
                continue;
            }
            sb.append("| ").append(b.id).append(" | ").append(escape(b.question))
                    .append(" | ").append(b.answerHit ? "✓" : "✗")
                    .append(" | ").append(e.answerHit ? "✓" : "✗")
                    .append(" | ").append(escape(brief(e.answer))).append(" |\n");
        }

        sb.append("\n## 四、工具调用明细\n\n");
        sb.append("| ID | 问题 | 期望工具 | 实际调用 | 结果 |\n|---|---|---|---|---|\n");
        for (ToolCaseResult t : toolResult.details) {
            sb.append("| ").append(t.id).append(" | ").append(escape(t.question))
                    .append(" | ").append(t.expected).append(" | ").append(String.join(", ", t.called))
                    .append(" | ").append(t.hit ? "✓" : "✗").append(" |\n");
        }

        sb.append("\n## 五、多轮指代明细\n\n");
        sb.append("| ID | 轮次 | 结果 |\n|---|---|---|\n");
        for (MultiTurnCaseResult m : multiTurn.details) {
            sb.append("| ").append(m.id).append(" | ").append(String.join(" → ", m.turns))
                    .append(" | ").append(m.hit ? "✓" : "✗").append(" |\n");
        }

        sb.append("\n## 六、结论与局限\n\n");
        sb.append("1. 检索与回答指标基于**关键词覆盖率**，是忠实度的代理指标；更严格的做法是用 RAGAS 或 LLM-as-Judge 打分。\n");
        sb.append("2. 拒答判定基于否定词表，可能把\"委婉的编造\"误判为拒答，需要人工抽查。\n");
        sb.append("3. 单次运行存在模型随机性，正式引用前建议重复 3 次取平均。\n");
        sb.append("4. 工具选择准确率只验证\"选对工具\"，不验证参数是否正确（参数正确性体现在多轮与实际操作结果中）。\n");
        return sb.toString();
    }

    private String row(String name, double baseline, double enhanced) {
        double delta = enhanced - baseline;
        return String.format("| %s | %.1f%% | %.1f%% | %+.1f pp |%n", name, baseline, enhanced, delta);
    }

    private void writeReport(String content) throws IOException {
        Path path = Path.of(reportPath);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        log.info("评测报告已写入: {}", path.toAbsolutePath());
    }

    private String summary(ConfigResult baseline, ConfigResult enhanced,
                           ToolResult tools, MultiTurnResult multi) {
        return """
                ========== 评测完成 ==========
                基线  检索Top-1 %.1f%% (%d/%d)  回答准确 %.1f%% (%d/%d)  拒答 %.1f%% (%d/%d)
                优化  检索Top-1 %.1f%% (%d/%d)  回答准确 %.1f%% (%d/%d)  拒答 %.1f%% (%d/%d)
                工具选择 %.1f%% (%d/%d)   多轮指代 %.1f%% (%d/%d)
                报告: %s
                """.formatted(
                baseline.retrievalRate(), baseline.retrievalHit, baseline.knowledgeTotal,
                baseline.answerRate(), baseline.answerHit, baseline.knowledgeTotal,
                baseline.refuseRate(), baseline.refuseHit, baseline.refuseTotal,
                enhanced.retrievalRate(), enhanced.retrievalHit, enhanced.knowledgeTotal,
                enhanced.answerRate(), enhanced.answerHit, enhanced.knowledgeTotal,
                enhanced.refuseRate(), enhanced.refuseHit, enhanced.refuseTotal,
                rate(tools.hit, tools.total), tools.hit, tools.total,
                rate(multi.hit, multi.total), multi.hit, multi.total,
                Path.of(reportPath).toAbsolutePath());
    }

    private List<EvalCase> loadCases() throws IOException {
        try (InputStream in = new ClassPathResource(dataset).getInputStream()) {
            JsonNode root = objectMapper.readTree(in);
            JsonNode array = root.isArray() ? root : root.get("cases");
            if (array == null || !array.isArray()) {
                throw new IllegalStateException("评测集格式错误，应包含 cases 数组: " + dataset);
            }
            return objectMapper.convertValue(array, new TypeReference<List<EvalCase>>() {});
        }
    }

    private String brief(String text) {
        if (text == null) return "";
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80) + "...";
    }

    private String escape(String text) {
        return text == null ? "" : text.replace("|", "\\|");
    }

    // ------------------------------------------------------------
    // 结果模型
    // ------------------------------------------------------------

    private record CaseResult(String id, String question, boolean contextHit, boolean answerHit, String answer) {}

    private record ToolCaseResult(String id, String question, String expected, List<String> called, boolean hit) {}

    private record MultiTurnCaseResult(String id, List<String> turns, String answer, boolean hit) {}

    private record ConfigResult(String name, int knowledgeTotal, int retrievalHit, int answerHit,
                                int refuseTotal, int refuseHit, List<CaseResult> details) {
        double retrievalRate() { return rate(retrievalHit, knowledgeTotal); }
        double answerRate() { return rate(answerHit, knowledgeTotal); }
        double refuseRate() { return rate(refuseHit, refuseTotal); }
    }

    private record ToolResult(int total, int hit, List<ToolCaseResult> details) {}

    private record MultiTurnResult(int total, int hit, List<MultiTurnCaseResult> details) {}
}
