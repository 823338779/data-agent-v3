package com.metricplatform.runtimeimpl.skills;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/** 启动时发现直接子目录中的技能，调用时按注册名称读取正文。 */
@Component
public final class FileSystemSkillRegistry {
    private static final Pattern FRONT_MATTER = Pattern.compile(
            "\\A\\uFEFF?---[\\t ]*\\R(.*?)^---[\\t ]*(?:\\R|\\z)", Pattern.DOTALL | Pattern.MULTILINE);

    private final Map<String, SkillMetadata> skills;

    public FileSystemSkillRegistry(@Value("${app.chat.skills.directory:./skills}") Path directory) throws IOException {
        Map<String, SkillMetadata> discovered = new TreeMap<>();
        Path root = directory.toAbsolutePath().normalize();
        if (Files.exists(root)) {
            try (var folders = Files.list(root)) {
                for (Path file : folders.filter(Files::isDirectory).map(folder -> folder.resolve("SKILL.md"))
                        .filter(Files::isRegularFile).sorted().toList()) {
                    SkillMetadata skill = metadata(file);
                    SkillMetadata previous = discovered.putIfAbsent(skill.name(), skill);
                    if (previous != null) {
                        throw new IllegalArgumentException("技能名称重复：" + skill.name() + "，"
                                + previous.skillPath() + "，" + file);
                    }
                }
            }
        }
        skills = Collections.unmodifiableMap(discovered);
    }

    /** 返回稳定排序的技能目录，供模型选择适用技能。 */
    public List<SkillMetadata> listSkills() {
        return List.copyOf(skills.values());
    }

    /** 只读取已注册技能；模型输入不会用于拼接文件路径。 */
    public String readSkill(String name) throws IOException {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("请提供技能名称 skill_name");
        }
        SkillMetadata skill = skills.get(name);
        if (skill == null) {
            throw new IllegalArgumentException("未找到技能：" + name);
        }
        String text = readText(skill.skillPath());
        return text.substring(frontMatter(text, skill.skillPath()).end());
    }

    private static SkillMetadata metadata(Path file) throws IOException {
        String header = frontMatter(readText(file), file).group(1);
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options)).load(header);
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("技能 YAML 格式错误：" + file, failure);
        }
        if (!(loaded instanceof Map<?, ?> fields)) {
            throw new IllegalArgumentException("技能 YAML 必须包含 name 和 description：" + file);
        }
        return new SkillMetadata(requiredText(fields, "name", file), requiredText(fields, "description", file), file);
    }

    private static String requiredText(Map<?, ?> fields, String key, Path file) {
        if (!(fields.get(key) instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("技能 " + key + " 必须是非空字符串：" + file);
        }
        return text.strip();
    }

    private static String readText(Path file) throws IOException {
        try {
            return Files.readString(file);
        } catch (IOException failure) {
            throw new IOException("无法读取 UTF-8 技能文件：" + file, failure);
        }
    }

    private static Matcher frontMatter(String text, Path file) {
        Matcher matcher = FRONT_MATTER.matcher(text);
        if (!matcher.find()) {
            throw new IllegalArgumentException("技能必须以 --- 包围的 YAML 元数据开头：" + file);
        }
        return matcher;
    }
}
