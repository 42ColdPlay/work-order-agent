package com.agent.wo.service;

import com.agent.wo.entity.WorkOrderStatus;
import com.agent.wo.mapper.WorkOrderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 工单种子数据初始化。
 * <p>
 * 只在表为空时写入，避免每次启动重复插入。
 * 之前这些数据放在 {@code @PostConstruct} 里，进程重启就丢；
 * 现在落到 work_order 表，编号同样走序列生成器（WO-yyyyMMdd-0001）。
 */
@Component
@Order(1)
public class WorkOrderDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(WorkOrderDataInitializer.class);

    private final WorkOrderMapper workOrderMapper;
    private final WorkOrderService workOrderService;

    public WorkOrderDataInitializer(WorkOrderMapper workOrderMapper,
                                    WorkOrderService workOrderService) {
        this.workOrderMapper = workOrderMapper;
        this.workOrderService = workOrderService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            long existing = workOrderMapper.count();
            if (existing > 0) {
                log.info("工单表已有 {} 条数据，跳过种子初始化", existing);
                return;
            }

            workOrderService.createWithStatus("服务器宕机排查",
                    "生产环境服务器 192.168.1.100 出现宕机，需要紧急排查",
                    "HIGH", "zhangsan", "lisi", WorkOrderStatus.PENDING);

            workOrderService.createWithStatus("数据库慢查询优化",
                    "订单模块数据库查询响应超过 5s，需要优化索引",
                    "MEDIUM", "zhangsan", "wangwu", WorkOrderStatus.IN_PROGRESS);

            workOrderService.createWithStatus("办公网络故障报修",
                    "3 楼办公区网络频繁掉线，需检查交换机",
                    "LOW", "zhaoliu", "lisi", WorkOrderStatus.PENDING);

            workOrderService.createWithStatus("新增报表功能开发",
                    "周报系统需要新增数据导出功能",
                    "MEDIUM", "wangwu", "zhaoliu", WorkOrderStatus.PENDING_APPROVAL);

            workOrderService.createWithStatus("权限配置异常修复",
                    "部分用户角色权限未生效，需核对角色映射",
                    "HIGH", "lisi", "wangwu", WorkOrderStatus.APPROVED);

            log.info("工单种子数据初始化完成，共 5 条");
        } catch (Exception e) {
            // 种子数据失败不应阻塞应用启动，工单功能仍可正常使用
            log.warn("工单种子数据初始化跳过: {}", e.getMessage());
        }
    }
}
