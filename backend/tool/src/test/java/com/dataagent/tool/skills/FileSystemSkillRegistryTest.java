package com.dataagent.tool.skills;

import com.dataagent.model.skills.ReadSkillArguments;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FileSystemSkillRegistryTest {
    @TempDir Path tempDir;

    @Test
    void readsIframeDesignGuidesOnDemand() throws IOException {
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(Path.of("..", "..", "skills"));
        ReadSkillTool tool = new ReadSkillTool(registry);
        String body = tool.call("{\"skill_name\":\"iframe-visuals\"}");
        for (String guide : new String[]{"illustration.md", "page-design.md", "data-visualization.md", "interaction.md"}) {
            assertTrue(body.contains(guide), guide);
            String content = tool.call("{\"skill_name\":\"iframe-visuals\",\"reference\":\"" + guide + "\"}");
            assertFalse(content.isBlank(), guide);
            assertFalse(body.contains(content), guide);
        }
    }

    @Test
    void discoversKnowledgeRetrievalSkill() throws IOException {
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(Path.of("..", "..", "skills"));
        assertTrue(registry.listSkills().stream().anyMatch(skill -> "knowledge-retrieval".equals(skill.name())
                && skill.description().contains("search_knowledge")));
        String body = new ReadSkillTool(registry).call("{\"skill_name\":\"knowledge-retrieval\"}");
        assertEquals(registry.readSkill("knowledge-retrieval"), body);
        for (String rule : new String[]{"立即", "单独调用", "ask_user", "不得", "更新时间", "答复", "章节", "普通文本", "\"question\"", "80 元", "100 元"}) {
            assertTrue(body.contains(rule), rule);
        }
    }

    @Test
    void readsSkillBodyWhenReferenceIsNullOrBlank() throws IOException {
        writeSkill("demo-skill", "Demo body", "guide.md", "Guide text");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertEquals("Demo body", registry.readSkill("demo-skill").strip());
        assertEquals("Demo body", registry.readSkill("demo-skill", null).strip());
        assertEquals("Demo body", registry.readSkill("demo-skill", "   ").strip());
    }

    @Test
    void readsRegisteredReferenceFileAndIgnoresSubdirectories() throws IOException {
        Path skillDir = writeSkill("demo-skill", "Demo body", "intent-to-mql.md", "MQL rules");
        Files.createDirectories(skillDir.resolve("references/nested"));
        Files.writeString(skillDir.resolve("references/nested/ignored.md"), "ignored");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertEquals("MQL rules", registry.readSkill("demo-skill", "intent-to-mql.md"));
        IllegalArgumentException nestedFailure = assertThrows(IllegalArgumentException.class,
                () -> registry.readSkill("demo-skill", "nested/ignored.md"));
        assertTrue(nestedFailure.getMessage().contains("intent-to-mql.md"));
    }

    @Test
    void rejectsPathTraversalReferenceName() throws IOException {
        writeSkill("demo-skill", "Demo body", "guide.md", "Guide text");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        assertThrows(IllegalArgumentException.class, () -> registry.readSkill("demo-skill", "../SKILL.md"));
        assertThrows(IllegalArgumentException.class, () -> registry.readSkill("demo-skill", "/etc/passwd"));
    }

    @Test
    void reportsClearErrorWhenSkillHasNoReferencesDirectory() throws IOException {
        Path skillDir = tempDir.resolve("plain-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: plain-skill\ndescription: Plain\n---\nBody\n");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(tempDir);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> registry.readSkill("plain-skill", "guide.md"));
        assertTrue(failure.getMessage().contains("没有可用参考文档"));
    }

    @Test
    void readSkillToolReadsBodyAndReference() throws IOException {
        writeSkill("demo-skill", "Demo body", "intent-to-mql.md", "MQL rules");
        ReadSkillTool tool = new ReadSkillTool(new FileSystemSkillRegistry(tempDir));

        assertEquals("Demo body", tool.call("{\"skill_name\":\"demo-skill\"}").strip());
        assertEquals("MQL rules", tool.call("{\"skill_name\":\"demo-skill\",\"reference\":\"intent-to-mql.md\"}"));
    }

    @Test
    void keepsReferenceVerbatim() throws IOException {
        String referenceText = "  \"a\"\n中\n";
        writeSkill("demo-skill", "Demo body", "guide.md", referenceText);
        ReadSkillTool skill = new ReadSkillTool(new FileSystemSkillRegistry(tempDir));
        assertEquals(referenceText, skill.execute(new ReadSkillArguments("demo-skill", "guide.md"), null).content());
        assertEquals(referenceText, skill.call("{\"skill_name\":\"demo-skill\",\"reference\":\"guide.md\"}"));
    }

    @Test
    void discoversAndReadsUserMemorySkill() throws IOException {
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(Path.of("..", "..", "skills"));
        assertTrue(registry.listSkills().stream().anyMatch(skill -> "user-memory".equals(skill.name())));
        String instructions = new ReadSkillTool(registry).call("{\"skill_name\":\"user-memory\"}");
        assertEquals(registry.readSkill("user-memory"), instructions);
        assertFalse(instructions.isBlank());
    }

    @Test
    void distinguishesDbtAssetDefinitionsFromUpstreamTables() throws IOException {
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(Path.of("..", "..", "skills"));
        String description = registry.listSkills().stream().filter(skill -> "dbt-asset-discovery".equals(skill.name()))
                .findFirst().orElseThrow().description();
        for (String term : new String[]{"指标", "维度", "数据集", "数据资产", "Git"}) {
            assertTrue(description.contains(term), term);
        }
        String body = registry.readSkill("dbt-asset-discovery");
        assertTrue(body.contains("当前仓库中有哪些表"));
        assertTrue(body.contains("ods_query") && body.contains("SHOW TABLES"));
        for (String name : new String[]{"dbt-asset-discovery", "dbt-mql-query", "dbt-model-development"}) {
            String instructions = registry.readSkill(name);
            assertTrue(instructions.contains("上游数据源") && instructions.contains("原始业务表"), name);
        }
    }

    @Test
    void loadsWorkspaceDbtMqlQuerySkillAndAllReferences() throws IOException {
        Path workspaceSkills = Path.of("..", "..", "skills").toAbsolutePath().normalize();
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(workspaceSkills);

        String body = registry.readSkill("dbt-mql-query");
        assertTrue(body.contains("dbt-asset-derivation.md"));
        assertTrue(body.contains("intent-to-mql.md"));
        assertTrue(body.contains("mql-examples.md"));
        assertTrue(body.contains("dataset-sql-fallback.md"));
        assertFalse(registry.readSkill("dbt-mql-query", "dbt-asset-derivation.md").isBlank());
        assertFalse(registry.readSkill("dbt-mql-query", "intent-to-mql.md").isBlank());
        assertFalse(registry.readSkill("dbt-mql-query", "mql-examples.md").isBlank());
        assertFalse(registry.readSkill("dbt-mql-query", "dataset-sql-fallback.md").isBlank());
        assertThrows(IllegalArgumentException.class, () -> registry.readSkill("dbt-metric-query"));
    }

    private Path writeSkill(String name, String body, String refName, String refBody) throws IOException {
        Path skillDir = tempDir.resolve(name);
        Files.createDirectories(skillDir.resolve("references"));
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: Test\n---\n" + body + "\n");
        Files.writeString(skillDir.resolve("references").resolve(refName), refBody);
        return skillDir;
    }
}
