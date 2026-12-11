package com.dataagent.tool.skills;

import com.dataagent.model.skills.SkillMetadata;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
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

    private final Map<String, SkillMetadata> skillsByName;
    private final Map<String, Map<String, Path>> referencesBySkill;

    public FileSystemSkillRegistry(@Value("${app.chat.skills.directory:./skills}") Path skillDirectory) throws IOException {
        Map<String, SkillMetadata> discoveredSkillsByName = new TreeMap<>();
        Map<String, Map<String, Path>> discoveredReferencesBySkill = new TreeMap<>();
        Path skillRootDirectory = skillDirectory.toAbsolutePath().normalize();
        if (Files.exists(skillRootDirectory)) {
            try (Stream<Path> skillDirectories = Files.list(skillRootDirectory)) {
                for (Path skillFile : skillDirectories.filter(Files::isDirectory).map(folder -> folder.resolve("SKILL.md"))
                        .filter(Files::isRegularFile).sorted().toList()) {
                    SkillMetadata skill = metadata(skillFile);
                    SkillMetadata previous = discoveredSkillsByName.putIfAbsent(skill.name(), skill);
                    if (previous != null) {
                        throw new IllegalArgumentException("技能名称重复：" + skill.name() + "，"
                                + previous.skillPath() + "，" + skillFile);
                    }
                    discoveredReferencesBySkill.put(skill.name(), scanReferences(skillFile.getParent().resolve("references")));
                }
            }
        }
        skillsByName = Collections.unmodifiableMap(discoveredSkillsByName);
        referencesBySkill = Collections.unmodifiableMap(discoveredReferencesBySkill);
    }

    /** 返回稳定排序的技能目录，供模型选择适用技能。 */
    public List<SkillMetadata> listSkills() {
        return List.copyOf(skillsByName.values());
    }

    /** 只读取已注册技能；模型输入不会用于拼接文件路径。 */
    public String readSkill(String name) throws IOException {
        return readSkill(name, null);
    }

    /** 按注册名称读取技能正文或白名单中的参考文档；模型输入仅作 Map 查找键。 */
    public String readSkill(String name, String reference) throws IOException {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("请提供技能名称 skill_name");
        }
        SkillMetadata skill = skillsByName.get(name);
        if (skill == null) {
            throw new IllegalArgumentException("未找到技能：" + name);
        }
        if (reference == null || reference.isBlank()) {
            String text = readText(skill.skillPath());
            return text.substring(frontMatter(text, skill.skillPath()).end());
        }
        String key = reference.strip();
        Map<String, Path> available = referencesBySkill.get(name);
        if (available.isEmpty()) {
            throw new IllegalArgumentException("技能 " + name + " 没有可用参考文档");
        }
        Path referencePath = available.get(key);
        if (referencePath == null) {
            throw new IllegalArgumentException("技能 " + name + " 未找到参考文档：" + key
                    + "，可用参考文档：" + String.join(", ", available.keySet()));
        }
        return readText(referencePath);
    }

    private static Map<String, Path> scanReferences(Path referencesDir) throws IOException {
        if (!Files.isDirectory(referencesDir)) {
            return Map.of();
        }
        Map<String, Path> references = new TreeMap<>();
        try (Stream<Path> entries = Files.list(referencesDir)) {
            for (Path entry : entries.filter(Files::isRegularFile).sorted().toList()) {
                references.put(entry.getFileName().toString(), entry);
            }
        }
        return Collections.unmodifiableMap(references);
    }

    private static SkillMetadata metadata(Path skillFile) throws IOException {
        String header = frontMatter(readText(skillFile), skillFile).group(1);
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options)).load(header);
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("技能 YAML 格式错误：" + skillFile, failure);
        }
        if (!(loaded instanceof Map<?, ?> fields)) {
            throw new IllegalArgumentException("技能 YAML 必须包含 name 和 description：" + skillFile);
        }
        return new SkillMetadata(requiredText(fields, "name", skillFile), requiredText(fields, "description", skillFile), skillFile);
    }

    private static String requiredText(Map<?, ?> fields, String key, Path skillFile) {
        if (!(fields.get(key) instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("技能 " + key + " 必须是非空字符串：" + skillFile);
        }
        return text.strip();
    }

    private static String readText(Path skillFile) throws IOException {
        try {
            return Files.readString(skillFile);
        } catch (IOException failure) {
            throw new IOException("无法读取 UTF-8 技能文件：" + skillFile, failure);
        }
    }

    private static Matcher frontMatter(String text, Path skillFile) {
        Matcher matcher = FRONT_MATTER.matcher(text);
        if (!matcher.find()) {
            throw new IllegalArgumentException("技能必须以 --- 包围的 YAML 元数据开头：" + skillFile);
        }
        return matcher;
    }
}
