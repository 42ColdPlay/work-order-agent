package com.agent.wo.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 业务编号序列 Mapper。
 */
@Mapper
public interface BizSequenceMapper {

    /**
     * 原子自增：不存在则插入 1，存在则 +1。
     * <p>
     * 单条 SQL 完成「判存 + 自增」，依赖 InnoDB 对主键行的排他锁保证并发安全，
     * 且只锁当前 (bizType, bizDate) 这一行，不同业务类型互不阻塞。
     */
    int upsertIncrement(@Param("bizType") String bizType,
                        @Param("bizDate") String bizDate,
                        @Param("prefix") String prefix);

    /**
     * 读取当前序号。必须在 {@link #upsertIncrement} 的同一事务内调用，
     * 否则可能读到其他事务提交后的值。
     */
    Integer selectCurrent(@Param("bizType") String bizType,
                          @Param("bizDate") String bizDate);
}
