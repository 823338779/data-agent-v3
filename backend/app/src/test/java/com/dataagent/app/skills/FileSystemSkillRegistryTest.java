package com.dataagent.app.skills;

import com.dataagent.tool.skills.FileSystemSkillRegistry;
import com.dataagent.tool.skills.SkillMetadata;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileSystemSkillRegistryTest {
    @TempDir
    Path directory;

    @Test
    void parsesBomCrLfAndMultilineYamlAndSortsMetadataByName() throws Exception {
        Path file = skill("z-folder", "\uFEFF---\r\nname: z-review\r\ndescription: >-\r\n  审查 Java\r\n  代码时使用\r\nlicense: MIT\r\n---\r\n# 正文\r\n保持换行。\r\n");
        skill("a-folder", "---\nname: a-report\ndescription: '报告: 汇总结果'\n---\n报告正文");
        Files.createDirectory(directory.resolve("not-a-skill"));
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(directory);
        assertThat(registry.listSkills()).extracting(SkillMetadata::name).containsExactly("a-report", "z-review");
        SkillMetadata metadata = registry.listSkills().get(1);
        assertThat(metadata.description()).isEqualTo("审查 Java 代码时使用");
        assertThat(metadata.skillPath()).isEqualTo(file.toAbsolutePath());
        assertThat(registry.readSkill("z-review")).isEqualTo("# 正文\r\n保持换行。\r\n");
    }

    @Test
    void readsTheCurrentBodyOnEachRequest() throws Exception {
        Path file = skill("review", "---\nname: review\ndescription: 审查\n---\n旧正文");
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(directory);
        Files.writeString(file, "---\nname: review\ndescription: 审查\n---\n最新正文");
        assertThat(registry.readSkill("review")).isEqualTo("最新正文");
        Files.delete(file);
        assertThatThrownBy(() -> registry.readSkill("review")).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void identifiesTheFileWhenUtf8DecodingFails() throws Exception {
        Path file = skill("invalid", "");
        Files.write(file, new byte[]{(byte) 0xc3, (byte) 0x28});
        assertThatThrownBy(() -> new FileSystemSkillRegistry(directory)).isInstanceOf(java.io.IOException.class)
                .hasMessageContaining(file.toString());
    }

    @Test
    void allowsAnAbsentDirectoryButRejectsAFileAsTheConfiguredRoot() throws Exception {
        assertThat(new FileSystemSkillRegistry(directory.resolve("missing")).listSkills()).isEmpty();
        Path file = Files.writeString(directory.resolve("file.txt"), "not a directory");
        assertThatThrownBy(() -> new FileSystemSkillRegistry(file)).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void reportsDuplicateNamesWithBothPaths() throws Exception {
        Path first = skill("first", "---\nname: review\ndescription: 审查\n---\n第一份");
        Path second = skill("second", "---\nname: review\ndescription: 审查\n---\n第二份");
        assertThatThrownBy(() -> new FileSystemSkillRegistry(directory)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("技能名称重复").hasMessageContaining("review")
                .hasMessageContaining(first.toString()).hasMessageContaining(second.toString());
    }

    @Test
    void rejectsMissingNonStringOrBlankRequiredFields() throws Exception {
        Path file = skill("invalid", "");
        for (String yaml : new String[]{"name: review", "name: review\ndescription: ' '",
                "name: 123\ndescription: 审查", "name: review\ndescription: [审查]", "- review"}) {
            Files.writeString(file, "---\n" + yaml + "\n---\n正文");
            assertThatThrownBy(() -> new FileSystemSkillRegistry(directory)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(file.toString());
        }
    }

    @Test
    void rejectsInvalidYamlDuplicateKeysAndUnclosedFrontMatter() throws Exception {
        Path file = skill("invalid", "");
        for (String content : new String[]{"# 没有 front matter", "---\nname: review\ndescription: 审查",
                "---\nname: review\ndescription: [\n---\n正文",
                "---\nname: review\nname: duplicate\ndescription: 审查\n---\n正文"}) {
            Files.writeString(file, content);
            assertThatThrownBy(() -> new FileSystemSkillRegistry(directory)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(file.toString());
        }
    }

    @Test
    void resolvesOnlyRegisteredNamesInsteadOfReadingUserSuppliedPaths() throws Exception {
        FileSystemSkillRegistry registry = new FileSystemSkillRegistry(directory);
        for (String name : new String[]{"missing", "../SKILL.md", directory.toString()}) {
            assertThatThrownBy(() -> registry.readSkill(name)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未找到技能");
        }
        assertThatThrownBy(() -> registry.readSkill(" ")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skill_name");
    }

    private Path skill(String folder, String content) throws Exception {
        return Files.writeString(Files.createDirectory(directory.resolve(folder)).resolve("SKILL.md"), content);
    }
}
