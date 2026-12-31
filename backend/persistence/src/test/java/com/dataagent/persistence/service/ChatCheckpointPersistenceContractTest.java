package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCheckpointPersistenceContractTest {

    @Test
    void nullableCheckpointColumnsAllowClearingToNullAndDropBusinessData() throws NoSuchFieldException {
        Field pendingField = ChatCheckpointEntity.class.getDeclaredField("pendingToolBatchJson");
        TableField pendingAnnotation = pendingField.getAnnotation(TableField.class);
        assertNotNull(pendingAnnotation);
        assertEquals("pending_tool_batch", pendingAnnotation.value());
        assertEquals(FieldStrategy.ALWAYS, pendingAnnotation.updateStrategy());

        Field workflowField = ChatCheckpointEntity.class.getDeclaredField("workflowInstanceId");
        TableField workflowAnnotation = workflowField.getAnnotation(TableField.class);
        assertNotNull(workflowAnnotation);
        assertEquals("workflow_instance_id", workflowAnnotation.value());
        assertEquals(FieldStrategy.ALWAYS, workflowAnnotation.updateStrategy());

        assertTrue(Arrays.stream(ChatCheckpointEntity.class.getDeclaredFields())
                .noneMatch(field -> "businessDataJson".equals(field.getName())));
    }

    @Test
    void flywayMigrationsHaveUniqueVersionNumbersAndIncludeV39WorkflowLink() throws IOException {
        Path migrationDir = Path.of("src", "main", "resources", "db", "migration");
        Set<String> versions = new HashSet<>();
        try (Stream<Path> files = Files.list(migrationDir)) {
            List<Path> sqlFiles = files.filter(path -> path.getFileName().toString().endsWith(".sql")).toList();
            assertFalse(sqlFiles.isEmpty());
            for (Path sql : sqlFiles) {
                String name = sql.getFileName().toString();
                String version = name.substring(0, name.indexOf("__"));
                assertTrue(versions.add(version), "Duplicate Flyway migration version: " + version + " (" + name + ")");
            }
        }
        assertTrue(versions.contains("V39"));
    }
}
