package com.agent.wo.service;

import com.agent.wo.entity.WorkOrder;
import com.agent.wo.entity.WorkOrderStatus;
import com.agent.wo.exception.WorkOrderException;
import com.agent.wo.mapper.WorkOrderMapper;
import com.agent.wo.model.CountItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工单服务 —— 数据库实现（原内存 Map 版本已下线）。
 * <p>
 * 三个设计要点：
 * <ul>
 *   <li><b>编号生成</b>：走 {@link BizNoGenerator}，格式 WO-yyyyMMdd-0001，
 *       按「业务类型 + 日期」隔离，重启不会重号；</li>
 *   <li><b>状态机</b>：流转合法性由 {@link WorkOrderStatus#canTransitionTo} 判定，
 *       非法流转在写库前就被拒绝；</li>
 *   <li><b>乐观锁</b>：更新带 version 条件，冲突时抛业务异常让调用方重试，
 *       而不是用悲观行锁把并发压成串行。</li>
 * </ul>
 */
@Service
public class WorkOrderService {

    private static final Logger log = LoggerFactory.getLogger(WorkOrderService.class);

    private static final Set<String> VALID_PRIORITIES = Set.of("HIGH", "MEDIUM", "LOW");

    private final WorkOrderMapper workOrderMapper;
    private final BizNoGenerator bizNoGenerator;

    public WorkOrderService(WorkOrderMapper workOrderMapper, BizNoGenerator bizNoGenerator) {
        this.workOrderMapper = workOrderMapper;
        this.bizNoGenerator = bizNoGenerator;
    }

    public WorkOrder getById(String id) {
        return workOrderMapper.findById(id);
    }

    public List<WorkOrder> getPendingOrders(String assigneeId) {
        if (assigneeId == null || assigneeId.isBlank()) {
            return List.of();
        }
        return workOrderMapper.findPendingByAssignee(assigneeId);
    }

    /**
     * 待审批列表。
     * <p>
     * 原实现有个 bug：收了 approverId 却完全没用，返回的是所有人的待审批。
     * 当前表结构没有审批人字段，所以先明确为「按状态查询」，
     * 等身份体系补齐后再按审批人过滤——宁可参数少，也不要留一个假参数误导模型。
     */
    public List<WorkOrder> getPendingApprovals() {
        return workOrderMapper.findPendingApprovals();
    }

    @Transactional
    public String create(String title, String description, String priority,
                         String reporterId, String assigneeId) {
        if (title == null || title.isBlank()) {
            throw new WorkOrderException("工单标题不能为空");
        }
        String normalizedPriority = normalizePriority(priority);
        String id = bizNoGenerator.nextWorkOrderNo();

        WorkOrder wo = new WorkOrder(id, title.trim(), description, normalizedPriority,
                WorkOrderStatus.PENDING, reporterId, assigneeId);
        workOrderMapper.insert(wo);
        log.info("创建工单: {} - {}", id, title);
        return id;
    }

    @Transactional
    public boolean reassign(String id, String newAssigneeId) {
        if (newAssigneeId == null || newAssigneeId.isBlank()) {
            throw new WorkOrderException("新的处理人不能为空");
        }
        WorkOrder wo = requireOrder(id);
        if (wo.getStatus() == WorkOrderStatus.COMPLETED || wo.getStatus() == WorkOrderStatus.CLOSED) {
            throw new WorkOrderException("工单 " + id + " 已" + wo.getStatus().getDisplayName() + "，不能转派");
        }
        int rows = workOrderMapper.updateAssignee(id, newAssigneeId, wo.getVersion());
        if (rows == 0) {
            throw new WorkOrderException("工单 " + id + " 已被其他人修改，请刷新后重试");
        }
        log.info("工单转派: {} → {}", id, newAssigneeId);
        return true;
    }

    @Transactional
    public void approve(String id, String comment) {
        transition(id, WorkOrderStatus.APPROVED, "审批通过，意见: " + comment);
    }

    @Transactional
    public void reject(String id, String reason) {
        transition(id, WorkOrderStatus.REJECTED, "审批驳回，原因: " + reason);
    }

    public String getProgress(String id) {
        WorkOrder wo = workOrderMapper.findById(id);
        if (wo == null) {
            return "工单不存在";
        }
        return switch (wo.getStatus()) {
            case PENDING -> "工单 [" + id + "] 待处理，当前处理人：" + wo.getAssigneeId();
            case IN_PROGRESS -> "工单 [" + id + "] 处理中，当前节点：实施中";
            case PENDING_APPROVAL -> "工单 [" + id + "] 待审批，等待审批人确认";
            case APPROVED -> "工单 [" + id + "] 已审批通过，流程结束";
            case REJECTED -> "工单 [" + id + "] 已驳回，等待重新提交";
            case COMPLETED -> "工单 [" + id + "] 已完成";
            case CLOSED -> "工单 [" + id + "] 已关闭";
        };
    }

    public Map<WorkOrderStatus, Long> getStatistics() {
        Map<WorkOrderStatus, Long> result = new LinkedHashMap<>();
        for (CountItem item : workOrderMapper.countByStatus()) {
            result.put(WorkOrderStatus.valueOf(item.getName()), item.getCnt());
        }
        return result;
    }

    public Map<String, Long> getPriorityStatistics() {
        Map<String, Long> result = new LinkedHashMap<>();
        for (CountItem item : workOrderMapper.countByPriority()) {
            result.put(item.getName(), item.getCnt());
        }
        return result;
    }

    public List<WorkOrder> search(String keyword, String status, String priority,
                                  String assigneeId, String reporterId) {
        String normalizedStatus = null;
        if (status != null && !status.isBlank()) {
            try {
                normalizedStatus = WorkOrderStatus.valueOf(status.trim().toUpperCase()).name();
            } catch (IllegalArgumentException e) {
                throw new WorkOrderException("不支持的状态值：" + status
                        + "，可选值：" + java.util.Arrays.toString(WorkOrderStatus.values()));
            }
        }
        String normalizedPriority = (priority == null || priority.isBlank())
                ? null : normalizePriority(priority);
        return workOrderMapper.search(keyword, normalizedStatus, normalizedPriority, assigneeId, reporterId);
    }

    // ------------------------------------------------------------

    private void transition(String id, WorkOrderStatus target, String logMessage) {
        WorkOrder wo = requireOrder(id);
        if (!wo.getStatus().canTransitionTo(target)) {
            throw new WorkOrderException("工单 " + id + " 当前状态为「"
                    + wo.getStatus().getDisplayName() + "」，不能变更为「" + target.getDisplayName() + "」");
        }
        int rows = workOrderMapper.updateStatus(id, target, wo.getVersion());
        if (rows == 0) {
            throw new WorkOrderException("工单 " + id + " 已被其他人修改，请刷新后重试");
        }
        log.info("工单 {} 状态 {} → {}（{}）", id, wo.getStatus(), target, logMessage);
    }

    private WorkOrder requireOrder(String id) {
        WorkOrder wo = workOrderMapper.findById(id);
        if (wo == null) {
            throw new WorkOrderException("工单 " + id + " 不存在");
        }
        return wo;
    }

    private String normalizePriority(String priority) {
        if (priority == null || priority.isBlank()) {
            throw new WorkOrderException("优先级不能为空，可选值：HIGH / MEDIUM / LOW");
        }
        String normalized = priority.trim().toUpperCase();
        if (!VALID_PRIORITIES.contains(normalized)) {
            throw new WorkOrderException("不支持的优先级：" + priority + "，可选值：HIGH / MEDIUM / LOW");
        }
        return normalized;
    }

    /**
     * 仅供种子数据初始化使用：按指定状态插入，跳过状态机校验。
     * 业务代码不应调用。
     */
    @Transactional
    public String createWithStatus(String title, String description, String priority,
                                   String reporterId, String assigneeId, WorkOrderStatus status) {
        String id = bizNoGenerator.nextWorkOrderNo();
        WorkOrder wo = new WorkOrder(id, title, description, normalizePriority(priority),
                status, reporterId, assigneeId);
        wo.setUpdatedAt(LocalDateTime.now());
        workOrderMapper.insert(wo);
        return id;
    }
}
