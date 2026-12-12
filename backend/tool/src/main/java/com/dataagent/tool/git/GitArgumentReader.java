package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;

/** 按 Git 工具的输入契约读取单个 JSON 对象，禁止标量类型强转。 */
final class GitArgumentReader {
    private static final ObjectMapper ARGUMENTS_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (CoercionInputShape shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();

    private GitArgumentReader() {}

    static <I> I read(String json, Class<I> inputType, String toolName) {
        try {
            I input = json == null ? null : ARGUMENTS_MAPPER.readValue(json, inputType);
            if (input != null) return input;
        } catch (JsonProcessingException invalid) {
            // 输入错误回执不包含用户原文。
        }
        throw new GitRepositoryException("INVALID_ARGUMENT", "请按 " + toolName + " 的参数定义提供 JSON 对象。");
    }
}
