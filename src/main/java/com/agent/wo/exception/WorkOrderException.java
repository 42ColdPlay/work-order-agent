package com.agent.wo.exception;

/**
 * 工单业务异常：状态非法、乐观锁冲突、参数不合法等。
 * <p>
 * 工具层会捕获它并把 message 原样返回给模型，
 * 让 Agent 能向用户解释「为什么这次操作没成功」，而不是抛一个 500。
 */
public class WorkOrderException extends RuntimeException {

    public WorkOrderException(String message) {
        super(message);
    }
}
