package com.agent.wo.entity;

import java.util.EnumSet;
import java.util.Set;

/**
 * 工单状态枚举 —— 同时承担状态机职责。
 * <p>
 * 把「允许的流转」收敛到枚举里，而不是散落在 Service 的 if-else：
 * 新增状态时只需要改这一处，且非法流转在进入数据库之前就被拦下。
 */
public enum WorkOrderStatus {

    PENDING("待处理"),
    IN_PROGRESS("处理中"),
    PENDING_APPROVAL("待审批"),
    APPROVED("已通过"),
    REJECTED("已驳回"),
    COMPLETED("已完成"),
    CLOSED("已关闭");

    private final String displayName;

    WorkOrderStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    /**
     * 当前状态允许流转到哪些状态。
     * <p>
     * 几条业务含义：驳回后可以重新处理或再次提交审批；
     * 终态（已完成/已关闭）不再允许任何流转。
     */
    public Set<WorkOrderStatus> allowedTransitions() {
        return switch (this) {
            case PENDING -> EnumSet.of(IN_PROGRESS, PENDING_APPROVAL, CLOSED);
            case IN_PROGRESS -> EnumSet.of(PENDING_APPROVAL, COMPLETED, CLOSED);
            case PENDING_APPROVAL -> EnumSet.of(APPROVED, REJECTED);
            case REJECTED -> EnumSet.of(IN_PROGRESS, PENDING_APPROVAL, CLOSED);
            case APPROVED -> EnumSet.of(COMPLETED, CLOSED);
            case COMPLETED -> EnumSet.of(CLOSED);
            case CLOSED -> EnumSet.noneOf(WorkOrderStatus.class);
        };
    }

    public boolean canTransitionTo(WorkOrderStatus target) {
        return target != null && allowedTransitions().contains(target);
    }
}
