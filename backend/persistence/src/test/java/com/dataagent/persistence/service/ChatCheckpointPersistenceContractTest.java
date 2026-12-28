package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCheckpointPersistenceContractTest {

    @Test
    void pendingToolBatchColumnAllowsClearingToNullOnUpdate() throws NoSuchFieldException {
        Field field = ChatCheckpointEntity.class.getDeclaredField("pendingToolBatchJson");
        TableField annotation = field.getAnnotation(TableField.class);
        assertNotNull(annotation);
        assertEquals(FieldStrategy.ALWAYS, annotation.updateStrategy());
    }

    @Test
    void flywayMigrationsHaveUniqueVersionNumbers() throws IOException {
        Path migrationDir = Path.of("src", "main", "resources", "db", "migration");
        Set<String> versions = new HashSet<>();
        try (Stream<Path> files = Files.list(migrationDir)) {
            List<Path> sqlFiles = files.filter(path -> path.getFileName().toString().endsWith(".sql")).toList();
            assertTrue(!sqlFiles.isEmpty());
            for (Path sql : sqlFiles) {
                String name = sql.getFileName().toString();
                String version = name.substring(0, name.indexOf("__"));
                assertTrue(versions.add(version), "Duplicate Flyway migration version: " + version + " (" + name + ")");
            }
        }
    }
}
