package com.agent.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Prompt 加载器 —— 以 classpath 下的 .st 文件为准，缺失时回退到代码内常量。
 * <p>
 * 之前的尴尬状态是：{@code prompts/*.st} 和 {@code PromptTemplates} 两套并存，
 * 但没有任何代码读 .st，改文件不生效。现在统一从这里取，落盘即生效（重启后）。
 */
@Component
public class PromptLoader {

    private static final Logger log = LoggerFactory.getLogger(PromptLoader.class);

    private final Resource systemPromptResource;
    private final Resource ragPromptResource;

    private final String systemPrompt;
    private final String ragPrompt;

    public PromptLoader(@Value("classpath:prompts/system-prompt.st") Resource systemPromptResource,
                        @Value("classpath:prompts/rag-prompt.st") Resource ragPromptResource) {
        this.systemPromptResource = systemPromptResource;
        this.ragPromptResource = ragPromptResource;
        this.systemPrompt = read(systemPromptResource, PromptTemplates.SYSTEM_PROMPT);
        this.ragPrompt = read(ragPromptResource, PromptTemplates.RAG_TEMPLATE);
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public String ragPrompt() {
        return ragPrompt;
    }

    public String ragPromptWithContext(String context) {
        return ragPrompt.replace("{context}", context);
    }

    private String read(Resource resource, String fallback) {
        try {
            if (!resource.exists()) {
                log.warn("Prompt 文件不存在，使用内置默认值: {}", resource.getDescription());
                return fallback;
            }
            String text = resource.getContentAsString(StandardCharsets.UTF_8);
            if (text.isBlank()) {
                log.warn("Prompt 文件为空，使用内置默认值: {}", resource.getDescription());
                return fallback;
            }
            log.info("已加载 Prompt: {} ({} 字符)", resource.getFilename(), text.length());
            return text;
        } catch (IOException e) {
            log.warn("Prompt 读取失败，使用内置默认值: {} - {}", resource.getDescription(), e.getMessage());
            return fallback;
        }
    }

    /** 仅供排查：当前是否用的是外部文件 */
    public boolean usingExternalFiles() {
        return systemPromptResource.exists() && ragPromptResource.exists();
    }
}
