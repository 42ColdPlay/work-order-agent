package com.agent.agent;

import com.agent.memory.chat.HybridChatMemory;
import com.agent.memory.longterm.LongTermMemoryService;
import com.agent.memory.longterm.MemoryExtractor;
import com.agent.memory.longterm.MemoryItem;
import com.agent.rag.RAGPipeline;
import com.agent.tool.ApprovalToolService;
import com.agent.tool.StatisticsToolService;
import com.agent.tool.WorkOrderToolService;
import com.agent.wo.service.WorkOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.AbstractChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
/**
 * 工单助手 Agent —— 核心编排器。
 * <p>
 * 编排链路：
 * <pre>
 * 用户输入 → 短期记忆（Redis + MySQL 窗口）
 *         → 长期记忆召回（向量库，用户画像/历史事实）
 *         → RAG 知识库检索
 *         → System Prompt 组装 → LLM 推理 → 输出
 *         → 异步记忆抽取（写回长期记忆）
 * </pre>
 */
@Service
public class WorkOrderAgent {

    private static final Logger log = LoggerFactory.getLogger(WorkOrderAgent.class);

    /**
     * 交给 ChatMemory 的候选条数。真正的上限由 token 预算控制，
     * 这里放宽到 40 是为了让 token 裁剪有足够的素材可用。
     */
    private static final int MEMORY_RETRIEVE_SIZE = 40;

    private final ChatClient chatClient;
    private final RAGPipeline ragPipeline;
    private final LongTermMemoryService longTermMemoryService;
    private final MemoryExtractor memoryExtractor;
    private final WorkOrderService workOrderService;
    private final ApprovalToolService approvalToolService;
    private final StatisticsToolService statisticsToolService;
    private final PromptLoader promptLoader;

    public WorkOrderAgent(ChatClient.Builder chatClientBuilder,
                          RAGPipeline ragPipeline,
                          HybridChatMemory chatMemory,
                          LongTermMemoryService longTermMemoryService,
                          MemoryExtractor memoryExtractor,
                          WorkOrderService workOrderService,
                          ApprovalToolService approvalToolService,
                          StatisticsToolService statisticsToolService,
                          PromptLoader promptLoader) {
        this.chatClient = chatClientBuilder
                .defaultAdvisors(
                        new SimpleLoggerAdvisor(),
                        new MessageChatMemoryAdvisor(chatMemory))
                .build();
        this.ragPipeline = ragPipeline;
        this.longTermMemoryService = longTermMemoryService;
        this.memoryExtractor = memoryExtractor;
        this.workOrderService = workOrderService;
        this.approvalToolService = approvalToolService;
        this.statisticsToolService = statisticsToolService;
        this.promptLoader = promptLoader;
    }

    /**
     * 非流式对话 —— 返回完整结果
     *
     * @param conversationId 会话标识（user_&lt;id&gt;），用于短期记忆隔离
     * @param username       业务系统里的真实用户名，用于身份注入与工具上下文
     */
    public String chat(String conversationId, String username, String message) {
        String systemText = buildSystemText(conversationId, username, message);

        String reply = chatClient.prompt()
                .user(message)
                .system(systemText)
                .advisors(a -> a
                        .param(AbstractChatMemoryAdvisor.CHAT_MEMORY_CONVERSATION_ID_KEY, conversationId)
                        .param(AbstractChatMemoryAdvisor.CHAT_MEMORY_RETRIEVE_SIZE_KEY, MEMORY_RETRIEVE_SIZE))
                .tools(workOrderTools(username), approvalToolService, statisticsToolService)
                .call()
                .content();

        memoryExtractor.extractAsync(conversationId, conversationId, message, reply);
        return reply;
    }

    /**
     * 流式对话 —— SSE 打字机效果
     */
    public Flux<String> chatStream(String conversationId, String username, String message) {
        String systemText = buildSystemText(conversationId, username, message);
        StringBuilder replyBuffer = new StringBuilder();

        return chatClient.prompt()
                .user(message)
                .system(systemText)
                .advisors(a -> a
                        .param(AbstractChatMemoryAdvisor.CHAT_MEMORY_CONVERSATION_ID_KEY, conversationId)
                        .param(AbstractChatMemoryAdvisor.CHAT_MEMORY_RETRIEVE_SIZE_KEY, MEMORY_RETRIEVE_SIZE))
                .tools(workOrderTools(username), approvalToolService, statisticsToolService)
                .stream()
                .content()
                .map(chunk -> {
                    replyBuffer.append(chunk);
                    return chunk;
                })
                .doOnComplete(() -> memoryExtractor.extractAsync(conversationId, conversationId, message, replyBuffer.toString()))
                .doOnError(e -> log.warn("流式对话异常，本轮不做记忆抽取: {}", e.getMessage()));
    }

    /**
     * 为本次请求创建绑定当前用户的工单工具实例。
     * <p>
     * 身份作为构造参数注入，而不是让模型通过参数传身份——
     * 既避免 Spring AI M6 把 ToolContext 写进 Schema，也堵住"模型可指定他人 ID"的越权口子。
     * 实例只持有两个引用，创建成本可以忽略。
     */
    private WorkOrderToolService workOrderTools(String username) {
        return new WorkOrderToolService(workOrderService, username);
    }

    /**
     * 组装 system prompt：角色设定 + 当前用户身份 + 长期记忆 + RAG 上下文。
     * <p>
     * 这里在 Java 侧完成渲染后直接传纯文本（而不是带 {context} 占位符的模板），
     * 避免记忆内容里出现的花括号被当成模板变量解析。
     */
    private String buildSystemText(String conversationId, String username, String message) {
        String context = ragPipeline.retrieve(message);

        // 长期记忆按会话主体（user_<id>）隔离，与 username 解耦：
        // username 可能变（改名），但记忆不应因此丢失
        List<MemoryItem> memories = longTermMemoryService.recall(conversationId, message);
        String memoryBlock = longTermMemoryService.formatForPrompt(memories);

        String ragInstruction = (context == null || context.isBlank())
                ? PromptTemplates.RAG_EMPTY_TEMPLATE
                : promptLoader.ragPromptWithContext(context);

        String identity = (username == null || username.isBlank())
                ? PromptTemplates.IDENTITY_ANONYMOUS
                : PromptTemplates.IDENTITY_TEMPLATE.formatted(username);

        StringBuilder systemText = new StringBuilder(promptLoader.systemPrompt());
        systemText.append("\n\n").append(identity);
        if (!memoryBlock.isBlank()) {
            systemText.append("\n\n").append(memoryBlock);
        }
        systemText.append("\n\n").append(ragInstruction);
        return systemText.toString();
    }
}
