package com.agent.wo.service;

import com.agent.wo.mapper.BizSequenceMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 业务编号生成器。
 * <p>
 * 编号格式：{@code 前缀-yyyyMMdd-4位序号}，例如 {@code WO-20261130-0001}。
 * <p>
 * 为什么不用自增主键 / UUID：
 * <ul>
 *   <li>自增主键：会暴露业务量，分库分表后无法保证全局唯一；</li>
 *   <li>UUID：不可读，作为对外单号体验差，且随机主键导致索引页分裂；</li>
 *   <li>「日期 + 日序号」：可读、可按日期归档、长度稳定。</li>
 * </ul>
 * 分类隔离靠 {@code bizType}：工单（WO）、任务（TK）等各自发号，互不串号。
 */
@Service
public class BizNoGenerator {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    /** 业务类型：工单 */
    public static final String BIZ_WORK_ORDER = "WO";

    private final BizSequenceMapper sequenceMapper;

    public BizNoGenerator(BizSequenceMapper sequenceMapper) {
        this.sequenceMapper = sequenceMapper;
    }

    /**
     * 生成下一个业务编号。
     *
     * @param bizType 业务类型，决定序列隔离维度
     * @param prefix  编号前缀，如 WO
     */
    @Transactional
    public String nextNo(String bizType, String prefix) {
        String bizDate = LocalDate.now().format(DATE_FMT);
        // 自增与读取必须在同一事务内：自增语句持有行锁，提交前其他事务无法修改该行
        sequenceMapper.upsertIncrement(bizType, bizDate, prefix);
        Integer current = sequenceMapper.selectCurrent(bizType, bizDate);
        if (current == null) {
            throw new IllegalStateException("编号序列生成失败: " + bizType + "/" + bizDate);
        }
        return "%s-%s-%04d".formatted(prefix, bizDate, current);
    }

    /** 工单号：WO-yyyyMMdd-0001 */
    public String nextWorkOrderNo() {
        return nextNo(BIZ_WORK_ORDER, "WO");
    }
}
