package dev.reactchat;

import dev.tool.ToolTurn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 将本轮生成的文件暂存到内存，交给对话事务与轮次一起提交。 */
@Component
final class OfficeTool implements ToolCallback {
    static final String NAME = "generate_office";
    private static final Logger LOG = LoggerFactory.getLogger(OfficeTool.class);
    private record Section(String heading, List<String> paragraphs) { }
    private record Document(String format, String title, List<Section> sections) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name(NAME)
            .description("在沙箱生成可下载的 Word(docx) 或 PowerPoint(pptx)。提供 format、title、sections。"
                    + "每节提供 heading 和 paragraphs 字符串数组。PPT 自动添加封面，每节一页，标题简短，每页最多五条短句。")
            .inputSchema(JsonSchemaGenerator.generateForType(Document.class)).build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String input) {
        return error("文件生成需要本轮会话上下文。");
    }

    @Override
    public String call(String input, ToolContext context) {
        ToolTurn turn = ToolTurn.from(context);
        UUID sessionId = turn.sessionId();
        if (input == null || input.length() > 128_000) return error("文档内容过长或为空。");
        Document doc;
        try {
            doc = JsonParser.fromJson(input, Document.class);
        } catch (RuntimeException invalid) {
            return error("请按工具参数格式提供文档内容。");
        }
        if (doc == null || !("docx".equals(doc.format()) || "pptx".equals(doc.format()))) {
            return error("请选择 docx 或 pptx 格式。");
        }
        boolean slides = "pptx".equals(doc.format());
        if (!textFits(doc.title(), slides ? 48 : 100) || doc.sections() == null || doc.sections().isEmpty()
                || doc.sections().size() > 60) return error("请提供简短标题和 1 至 60 个章节。");
        for (Section section : doc.sections()) {
            if (section == null || !textFits(section.heading(), slides ? 30 : 200)
                    || section.paragraphs() == null || section.paragraphs().isEmpty()
                    || (slides && section.paragraphs().size() > 5)
                    || section.paragraphs().stream().anyMatch(p -> !textFits(p, slides ? 40 : 16_000))) {
                return error("请为每节提供标题与正文。PPT 每页标题最多 30 字，正文最多 5 条，每条最多 40 字。");
            }
        }
        try {
            byte[] content = OfficeSandbox.render(JsonParser.toJson(doc));
            String filename = doc.title().strip().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_") + "." + doc.format();
            UUID id = UUID.randomUUID();
            turn.addArtifact(new ToolTurn.Artifact(id, filename, content));
            return JsonParser.toJson(Map.of("filename", filename, "url", "/api/sessions/" + sessionId + "/artifacts/" + id));
        } catch (IOException failure) {
            LOG.warn("会话 {} 的 Office 沙箱执行失败", sessionId, failure);
            return error("文件生成失败，请检查 Docker 服务和 react-chat-office:1 镜像。");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return error("文件生成已中断。");
        }
    }

    private static boolean textFits(String text, int limit) {
        return text != null && !text.isBlank() && text.length() <= limit
                && text.chars().noneMatch(Character::isISOControl);
    }

    private static String error(String message) {
        return JsonParser.toJson(Map.of("error", message));
    }
}
