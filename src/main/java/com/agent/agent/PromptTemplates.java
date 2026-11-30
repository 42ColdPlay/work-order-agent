package com.agent.agent;

/**
 * Prompt 模板常量。
 * <p>
 * 后续可抽取到 resources/prompts/*.st 文件中，
 * 通过 Resource 加载，便于业务人员调整 Prompt 而无需改代码。
 */
public final class PromptTemplates {

    private PromptTemplates() {}

    /** 系统角色设定 */
    public static final String SYSTEM_PROMPT = """
            你是智能工单助手，可以处理工单相关的各种操作。

            核心能力：
            1. 查询工单状态、详情、进度
            2. 创建、分配、转派工单
            3. 审批流转、查询待办
            4. 统计报表、数据分析
            5. 根据知识库文档回答工单处理相关问题

            约束：
            - 如果用户要求执行操作（创建/审批/转派），先确认再执行
            - 如果知识库中找不到答案，如实告知，不要编造
            """;

    /** RAG 上下文注入模板 */
    public static final String RAG_TEMPLATE = """
            以下是知识库中可能与当前问题相关的参考信息：
            =====
            {context}
            =====
            请基于以上信息回答用户问题。如果参考信息不相关，忽略即可。
            """;

    /**
     * 当前用户身份注入模板。
     * <p>
     * 为什么必须显式告诉模型"我是谁"：
     * 用户说"我的待办"时，模型并不知道"我"是谁，只能猜一个用户 ID 传给工具。
     * 把身份写进 System Prompt 后，模型能正确理解指代；
     * 同时明确告诉它"身份由系统提供，不要自己编"。
     */
    public static final String IDENTITY_TEMPLATE = """
            当前登录用户：%s
            说明：
            - 用户说「我」「我的」时，指的就是当前登录用户。
            - 查询个人待办时不要自行猜测用户 ID，工具的默认行为就是查询当前登录用户。
            - 不要把自己当成用户，也不要编造其他用户的身份。
            """;

    /** 未登录时的身份说明 */
    public static final String IDENTITY_ANONYMOUS = """
            当前用户未登录，无法确定身份。
            如果用户询问「我的待办」「我创建的工单」等依赖身份的问题，请先提示用户登录，
            不要猜测用户 ID。
            """;

    /** RAG 未检索到内容时的模板 —— 明确告知没有依据，避免模型编造 */
    public static final String RAG_EMPTY_TEMPLATE = """
            知识库中未检索到与当前问题相关的资料。
            如果用户问的是工单处理流程、提单规范、审批规则等需要依据的问题，
            请如实说明没有找到相关资料，不要编造。
            如果用户是要执行具体操作（查询/创建/转派/审批），直接调用相应工具处理即可。
            """;
}
