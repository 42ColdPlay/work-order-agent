package com.agent.wo.mapper;

import com.agent.wo.entity.WorkOrder;
import com.agent.wo.entity.WorkOrderStatus;
import com.agent.wo.model.CountItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 工单 Mapper。
 * <p>
 * 所有更新操作都带 {@code version} 条件（乐观锁），
 * 返回受影响行数为 0 表示记录已被其他请求修改。
 */
@Mapper
public interface WorkOrderMapper {

    int insert(WorkOrder workOrder);

    WorkOrder findById(@Param("id") String id);

    /** 某处理人的待办：待处理 + 处理中 */
    List<WorkOrder> findPendingByAssignee(@Param("assigneeId") String assigneeId);

    /** 所有待审批工单（当前无审批人字段，按状态维度返回） */
    List<WorkOrder> findPendingApprovals();

    /** 关键词 + 多条件搜索 */
    List<WorkOrder> search(@Param("keyword") String keyword,
                           @Param("status") String status,
                           @Param("priority") String priority,
                           @Param("assigneeId") String assigneeId,
                           @Param("reporterId") String reporterId);

    /** 转派（乐观锁） */
    int updateAssignee(@Param("id") String id,
                       @Param("assigneeId") String assigneeId,
                       @Param("version") Integer version);

    /** 状态流转（乐观锁） */
    int updateStatus(@Param("id") String id,
                     @Param("status") WorkOrderStatus status,
                     @Param("version") Integer version);

    long count();

    List<CountItem> countByStatus();

    List<CountItem> countByPriority();
}
