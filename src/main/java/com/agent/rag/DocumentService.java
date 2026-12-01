package com.agent.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 文档解析与切片服务。
 * <p>
 * 切片策略：**先按 Markdown 二级标题分节，再按长度切**。
 * <p>
 * 为什么不是纯按长度切：这份 SOP 只有几百字，纯长度切（1000 字符）只会得到 1 个切片，
 * 检索时无论问什么都命中同一段，RAG 等于没有区分度。按标题切分后，
 * "故障分类""提交流程""审批规则" 各自成块，检索才有意义。
 * 长节再走长度切分并保留重叠，避免语义被切断。
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    private static final int CHUNK_SIZE = 1000;
    private static final int CHUNK_OVERLAP = 200;

    /**
     * 从文本创建文档切片。
     * <p>
     * 每个切片使用「源文件 + 序号」生成确定性 ID，
     * 这样重复加载同一份文档时会覆盖而不是产生重复数据。
     */
    public List<Document> chunkText(String sourceName, String text) {
        List<Document> chunks = new ArrayList<>();

        for (String section : splitByHeading(text)) {
            appendSection(sourceName, section, chunks);
        }

        log.info("文档 [{}] 切分为 {} 个切片", sourceName, chunks.size());
        return chunks;
    }

    /**
     * 按 Markdown 二级标题切节；标题行归入该节，保证切片自带语义上下文。
     */
    private List<String> splitByHeading(String text) {
        List<String> sections = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String line : text.split("\\R")) {
            if (line.startsWith("## ") && current.length() > 0) {
                sections.add(current.toString().trim());
                current.setLength(0);
            }
            current.append(line).append("\n");
        }
        if (!current.toString().isBlank()) {
            sections.add(current.toString().trim());
        }
        return sections;
    }

    /**
     * 单节超长时按段落累加切分，保留重叠窗口。
     */
    private void appendSection(String sourceName, String section, List<Document> chunks) {
        if (section.length() <= CHUNK_SIZE) {
            chunks.add(buildDocument(sourceName, section, chunks.size()));
            return;
        }

        StringBuilder currentChunk = new StringBuilder();
        for (String paragraph : section.split("\\n\\s*\\n")) {
            String trimmed = paragraph.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            if (currentChunk.length() + trimmed.length() > CHUNK_SIZE && currentChunk.length() > 0) {
                chunks.add(buildDocument(sourceName, currentChunk.toString(), chunks.size()));
                String overlap = currentChunk.length() > CHUNK_OVERLAP
                        ? currentChunk.substring(currentChunk.length() - CHUNK_OVERLAP)
                        : currentChunk.toString();
                currentChunk = new StringBuilder(overlap);
            }
            currentChunk.append(trimmed).append("\n");
        }
        if (currentChunk.length() > 0) {
            chunks.add(buildDocument(sourceName, currentChunk.toString(), chunks.size()));
        }
    }

    private Document buildDocument(String sourceName, String content, int index) {
        String id = UUID.nameUUIDFromBytes(
                (sourceName + "#" + index).getBytes(StandardCharsets.UTF_8)).toString();

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("source", sourceName);
        metadata.put("chunkIndex", index);

        return new Document(id, content, metadata);
    }

    /**
     * 从 classpath 加载文档资源。
     * <p>
     * 显式指定 UTF-8：避免在非 UTF-8 默认字符集的机器上中文乱码。
     */
    public String loadClasspathDoc(String path) {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(path)) {
            if (is == null) {
                log.warn("文档未找到: {}", path);
                return "";
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("加载文档失败: {}", path, e);
            return "";
        }
    }
}
