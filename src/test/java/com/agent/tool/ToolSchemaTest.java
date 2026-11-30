package com.agent.tool;

import com.agent.wo.entity.WorkOrder;
import com.agent.wo.service.WorkOrderService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbacks;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具 Schema 与身份注入的约束测试。
 * <p>
 * 守护三条设计红线，避免后续重构时被无意破坏：
 * <ol>
 *   <li>身份上下文不能出现在 Function Calling Schema 里（M6 会把 ToolContext 写进 Schema）；</li>
 *   <li>由"当前用户"决定的参数（查谁的待办、谁创建的）不能交给模型填写；</li>
 *   <li>未显式传 assigneeId 时，必须落到当前登录用户。</li>
 * </ol>
 * Schema 生成只依赖方法签名，因此这里传入 null 的 Service 即可。
 */
class ToolSchemaTest {

    private Map<String, ToolDefinition> definitionsOf(Object toolObject) {
        return Arrays.stream(ToolCallbacks.from(toolObject))
                .map(ToolCallback::getToolDefinition)
                .collect(Collectors.toMap(ToolDefinition::name, Function.identity()));
    }

    @Test
    void identityContextMustNotLeakIntoFunctionCallingSchema() {
        Map<String, ToolDefinition> defs = definitionsOf(new WorkOrderToolService(null, null));

        ToolDefinition pending = defs.get("getPendingWorkOrders");
        assertNotNull(pending, "应存在 getPendingWorkOrders 工具");

        String schema = pending.inputSchema();
        assertFalse(schema.contains("toolContext"),
                "身份上下文不应出现在入参 Schema 中，实际为: " + schema);
        assertTrue(schema.contains("assigneeId"), "assigneeId 应作为可选参数保留");
    }

    @Test
    void createWorkOrderMustNotAcceptReporterFromModel() {
        Map<String, ToolDefinition> defs = definitionsOf(new WorkOrderToolService(null, null));

        String schema = defs.get("createWorkOrder").inputSchema();
        assertFalse(schema.contains("reporterId"),
                "创建人应由服务端注入，不能由模型指定，实际为: " + schema);
        assertTrue(schema.contains("assigneeId"), "处理人仍由模型根据用户意图指定");
    }

    @Test
    void approvalToolsHaveNoFakeApproverParameter() {
        Map<String, ToolDefinition> defs = definitionsOf(new ApprovalToolService(null));

        String schema = defs.get("getPendingApprovals").inputSchema();
        assertFalse(schema.contains("approverId"),
                "待审批查询不应保留未使用的 approverId 参数，实际为: " + schema);
    }

    @Test
    void pendingQueryFallsBackToCurrentUser() {
        AtomicReference<String> captured = new AtomicReference<>();
        WorkOrderService fake = new WorkOrderService(null, null) {
            @Override
            public List<WorkOrder> getPendingOrders(String assigneeId) {
                captured.set(assigneeId);
                return List.of();
            }
        };

        WorkOrderToolService tools = new WorkOrderToolService(fake, "zhangsan");
        tools.getPendingWorkOrders(null);
        assertEquals("zhangsan", captured.get(), "不传 assigneeId 时应查询当前登录用户");

        tools.getPendingWorkOrders("lisi");
        assertEquals("lisi", captured.get(), "显式指定时应尊重参数");
    }

    @Test
    void createWorkOrderUsesCurrentUserAsReporter() {
        AtomicReference<String> reporter = new AtomicReference<>();
        WorkOrderService fake = new WorkOrderService(null, null) {
            @Override
            public String create(String title, String description, String priority,
                                 String reporterId, String assigneeId) {
                reporter.set(reporterId);
                return "WO-20261130-0001";
            }
        };

        WorkOrderToolService tools = new WorkOrderToolService(fake, "zhangsan");
        String result = tools.createWorkOrder("标题", "描述", "HIGH", "lisi");

        assertEquals("zhangsan", reporter.get(), "创建人必须是当前登录用户，不能由模型指定");
        assertTrue(result.contains("WO-20261130-0001"));
    }
}
