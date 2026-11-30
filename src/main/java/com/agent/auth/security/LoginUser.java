package com.agent.auth.security;

/**
 * 登录用户信息 —— JWT 解析后放入 SecurityContext 的 principal。
 * <p>
 * 之前 principal 只放了一个 userId，导致下游拿不到 username，
 * 只能拼出一个 {@code user_1} 这样的字符串，和业务系统里的
 * {@code zhangsan / lisi} 对不上，于是「我的待办」永远查不到数据。
 * <p>
 * conversationId 保持 {@code user_<id>} 的格式，是为了兼容已经落库的
 * 会话记忆与向量命名空间，避免历史数据失效。
 */
public record LoginUser(Long id, String username) {

    public String conversationId() {
        return "user_" + id;
    }
}
