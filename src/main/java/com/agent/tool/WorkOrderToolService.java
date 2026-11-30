package com.agent.tool;

import com.agent.wo.entity.WorkOrder;
import com.agent.wo.exception.WorkOrderException;
import com.agent.wo.service.WorkOrderService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * 工单查询与创建相关工具（请求级实例）。
 * <p>
 * <b>为什么不是单例 Bean：</b>工具有"当前用户"这一上下文，而 Spring AI 1.0.0-M6 会把
 * {@code ToolContext} 参数原样写进 Function Calling Schema（已用单测验证），
 * 模型会被要求自己填一个工具上下文对象——既荒谬，也给了伪造身份的空间。
 * <p>
 * 因此改成：<b>每次请求 new 一个实例，把用户名作为构造参数注入</b>。
 * 这样身份只存在于 Java 对象里，不出现在 Schema 中，模型只能看到「可选的 assigneeId」。
 */
public class WorkOrderToolService {

    private final WorkOrderService workOrderService;

    /** 当前登录用户名，由 Agent 在每次请求时注入；未登录为 null */
    private final String username;

    public WorkOrderToolService(WorkOrderService workOrderService, String username) {
        this.workOrderService = workOrderService;
        this.username = username;
    }

    @Tool(description = "根据工单 ID 查询工单的详细信息，包括标题、状态、当前处理人、创建时间等")
    public WorkOrder getWorkOrderById(
            @ToolParam(description = "工单 ID，格式如 WO-20261130-0001") String workOrderId) {
        return workOrderService.getById(workOrderId);
    }

    /**
     * 查询待办。
     * <p>
     * assigneeId 不传时默认查当前登录用户——"我的待办"不需要模型猜 ID；
     * 保留该参数是为了支持"查一下 lisi 的待办"这类管理员诉求。
     */
    @Tool(description = "查询待办工单列表。不传 assigneeId 时查询当前登录用户的待办")
    public List<WorkOrder> getPendingWorkOrders(
            @ToolParam(description = "处理人用户 ID；查询本人待办时请留空", required = false) String assigneeId) {
        String target = (assigneeId == null || assigneeId.isBlank()) ? username : assigneeId.trim();
        if (target == null || target.isBlank()) {
            return List.of();
        }
        return workOrderService.getPendingOrders(target);
    }

    /**
     * 创建工单。
     * <p>
     * 创建人从当前用户取，不作为工具参数：
     * 让模型填"谁创建的"既没有意义（一定是当前用户），又给了伪造空间。
     */
    @Tool(description = "创建一条新的工单，返回创建后的工单 ID")
    public String createWorkOrder(
            @ToolParam(description = "工单标题") String title,
            @ToolParam(description = "工单描述/内容") String description,
            @ToolParam(description = "优先级: HIGH/MEDIUM/LOW") String priority,
            @ToolParam(description = "处理人用户 ID") String assigneeId) {
        if (username == null || username.isBlank()) {
            return "工单创建失败：无法识别当前登录用户，请先登录";
        }
        try {
            String id = workOrderService.create(title, description, priority, username, assigneeId);
            return "工单创建成功，工单号：" + id + "，创建人：" + username;
        } catch (WorkOrderException e) {
            return "工单创建失败：" + e.getMessage();
        }
    }

    @Tool(description = "将工单转派给其他处理人")
    public String reassignWorkOrder(
            @ToolParam(description = "工单 ID") String workOrderId,
            @ToolParam(description = "新的处理人用户 ID") String newAssigneeId) {
        try {
            workOrderService.reassign(workOrderId, newAssigneeId);
            return "工单 " + workOrderId + " 已转派给 " + newAssigneeId;
        } catch (WorkOrderException e) {
            return "转派失败：" + e.getMessage();
        }
    }

    @Tool(description = "查询工单处理进度和当前所在的审批节点")
    public String getWorkOrderProgress(
            @ToolParam(description = "工单 ID") String workOrderId) {
        return workOrderService.getProgress(workOrderId);
    }

    @Tool(description = "按关键字搜索工单，支持按标题/描述模糊匹配，同时可按状态、优先级、处理人等条件过滤")
    public List<WorkOrder> searchWorkOrders(
            @ToolParam(description = "搜索关键词，匹配标题和描述") String keyword,
            @ToolParam(description = "按状态过滤：PENDING / IN_PROGRESS / PENDING_APPROVAL / APPROVED / REJECTED / COMPLETED / CLOSED，可选") String status,
            @ToolParam(description = "按优先级过滤：HIGH / MEDIUM / LOW，可选") String priority,
            @ToolParam(description = "按处理人 ID 过滤，可选") String assigneeId,
            @ToolParam(description = "按创建人 ID 过滤，可选") String reporterId) {
        try {
            return workOrderService.search(keyword, status, priority, assigneeId, reporterId);
        } catch (WorkOrderException e) {
            return List.of();
        }
    }
}
