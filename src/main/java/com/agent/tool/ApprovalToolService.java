package com.agent.tool;

import com.agent.wo.exception.WorkOrderException;
import com.agent.wo.service.WorkOrderService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

/**
 * 审批流转相关工具。
 */
@Service
public class ApprovalToolService {

    private final WorkOrderService workOrderService;

    public ApprovalToolService(WorkOrderService workOrderService) {
        this.workOrderService = workOrderService;
    }

    @Tool(description = "审批通过工单，将工单流转到下一个节点")
    public String approveWorkOrder(
            @ToolParam(description = "工单 ID") String workOrderId,
            @ToolParam(description = "审批意见") String comment) {
        try {
            workOrderService.approve(workOrderId, comment);
            return "工单 " + workOrderId + " 已审批通过。";
        } catch (WorkOrderException e) {
            return "审批失败：" + e.getMessage();
        }
    }

    @Tool(description = "驳回工单，退回到上一节点")
    public String rejectWorkOrder(
            @ToolParam(description = "工单 ID") String workOrderId,
            @ToolParam(description = "驳回原因") String reason) {
        try {
            workOrderService.reject(workOrderId, reason);
            return "工单 " + workOrderId + " 已驳回，原因：" + reason;
        } catch (WorkOrderException e) {
            return "驳回失败：" + e.getMessage();
        }
    }

    /**
     * 待审批列表。
     * <p>
     * 去掉了原来的 approverId 参数——它此前被接收但完全没有使用，
     * 会让模型误以为"可以按审批人查询"，实际返回所有人的待审批。
     * 等工单表补上审批人字段后再按人过滤。
     */
    @Tool(description = "查询当前所有待审批的工单列表")
    public String getPendingApprovals() {
        var list = workOrderService.getPendingApprovals();
        if (list.isEmpty()) {
            return "暂无待审批工单。";
        }
        StringBuilder sb = new StringBuilder("待审批工单列表：\n");
        for (int i = 0; i < list.size(); i++) {
            var wo = list.get(i);
            sb.append(i + 1).append(". [").append(wo.getId()).append("] ")
                    .append(wo.getTitle()).append(" — ").append(wo.getStatus().getDisplayName()).append("\n");
        }
        return sb.toString();
    }
}
