package com.datagent.api;

import com.datagent.persistence.SessionStore;
import com.datagent.session.PostgresTest;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class ModelingSessionIntegrationTest extends PostgresTest {
    @TempDir static Path root;
    static final String MAIN = "dbt-dev", OWNER = "general", HEAD = "HEAD";
    @Autowired ModelingSessionService modeling;
    @Autowired SessionStore store;

    @DynamicPropertySource static void repository(DynamicPropertyRegistry registry) {
        registry.add("agent.modeling.git.repository", () -> root.resolve("remote.git").toString());
        registry.add("agent.modeling.git.cache", () -> root.resolve("cache").toString());
    }

    @Test void retryKeepsOriginalBaseAndEachSessionOwnsItsRef() throws Exception {
        Path remote = root.resolve("remote.git");
        Path seed = Files.createDirectory(root.resolve("seed"));
        git(root,"init","--bare",remote.toString());
        git(seed,"init","-b",MAIN);
        commit(seed);
        git(seed,"push",remote.toString(),MAIN);
        UUID key = UUID.randomUUID();
        String first = modeling.create(OWNER, MAIN, key);
        String base = git(seed,"rev-parse",HEAD);
        commit(seed);
        git(seed,"push",remote.toString(),MAIN);
        assertThat(modeling.create(OWNER, MAIN, key)).isEqualTo(first);
        assertThat(git(remote,"rev-parse","agent/"+first)).isEqualTo(base);
        String second = modeling.create(OWNER, MAIN, UUID.randomUUID());
        assertThat(git(remote,"rev-parse","agent/"+second)).isEqualTo(git(seed,"rev-parse",HEAD));
        assertThat(store.snapshot(first).modeling().baseSha()).isEqualTo(base);
        assertThat(store.beginRun(first,MAIN)).isNotEmpty();
        assertThatThrownBy(() -> modeling.create(OWNER,"other",key)).isInstanceOf(RuntimeException.class);
    }

    private static void commit(Path seed) throws Exception {
        git(seed,"-c","user.name=Test","-c","user.email=test@example.invalid","commit","--allow-empty","-m",OWNER);
    }

    static String git(Path dir,String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        Collections.addAll(command,args);
        Process proc = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String result = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        assertThat(proc.waitFor()).as(result).isZero();
        return result;
    }
}
