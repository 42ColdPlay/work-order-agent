package com.agent.wo.controller;

import com.agent.wo.entity.WorkOrder;
import com.agent.wo.service.WorkOrderService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 工单 REST API。
 * <p>
 * 底层已从内存 Map 切换到 MySQL（work_order 表），
 * 编号由 biz_sequence 生成，格式 WO-yyyyMMdd-0001。
 * Agent 的 @Tool 与这里共用同一个 WorkOrderService。
 */
@RestController
@RequestMapping("/api/work-orders")
public class WorkOrderController {

    private final WorkOrderService workOrderService;

    public WorkOrderController(WorkOrderService workOrderService) {
        this.workOrderService = workOrderService;
    }

    @GetMapping("/{id}")
    public WorkOrder getById(@PathVariable String id) {
        return workOrderService.getById(id);
    }

    @GetMapping("/pending/{assigneeId}")
    public List<WorkOrder> getPending(@PathVariable String assigneeId) {
        return workOrderService.getPendingOrders(assigneeId);
    }

    @PostMapping
    public String create(@RequestBody CreateRequest req) {
        return workOrderService.create(req.title, req.description, req.priority, req.reporterId, req.assigneeId);
    }

    @PostMapping("/{id}/reassign")
    public boolean reassign(@PathVariable String id, @RequestParam String newAssigneeId) {
        return workOrderService.reassign(id, newAssigneeId);
    }

    @PostMapping("/{id}/approve")
    public void approve(@PathVariable String id, @RequestParam String comment) {
        workOrderService.approve(id, comment);
    }

    @PostMapping("/{id}/reject")
    public void reject(@PathVariable String id, @RequestParam String reason) {
        workOrderService.reject(id, reason);
    }

    record CreateRequest(String title, String description, String priority,
                         String reporterId, String assigneeId) {}
}
