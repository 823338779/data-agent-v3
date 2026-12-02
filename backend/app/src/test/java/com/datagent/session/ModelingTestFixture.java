package com.datagent.session;

import com.datagent.api.ModelingSessionService;
import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import com.datagent.tool.execution.ToolExecution;
import com.datagent.tool.git.EditModelFilesTool;
import com.datagent.tool.git.ModelingGitRepository;
import com.datagent.persistence.SessionStore.Binding;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

public abstract class ModelingTestFixture extends PostgresTest {
    protected static final String MAIN="main", OWNER="general", TOOL="edit_model_files", FILE="models/ratio.yml";
    @TempDir protected static Path root;
    @Autowired protected ModelingSessionService modeling;
    @Autowired protected SessionStore sessions;
    @Autowired private ToolExecution tools;
    /** 为建模回放提供与运行时一致的编辑回调。 */
    @Autowired private EditModelFilesTool editor;
    @Autowired protected ObjectMapper json;
    @MockitoSpyBean protected ModelingGitRepository git;
    protected String session, run, parent, task;
    protected Path remote;

    @DynamicPropertySource static void bind(DynamicPropertyRegistry properties) {
        properties.add("agent.modeling.git.repository", () -> root.resolve("remote").toString());
        properties.add("agent.modeling.git.cache", () -> root.resolve("objects").toString());
    }
    @BeforeEach protected void prepare() throws Exception {
        remote=root.resolve("remote");
        if (!Files.exists(remote)) {
            command(root,"init","-b",MAIN,remote.toString());
            Files.createDirectories(remote.resolve("models"));
            Files.writeString(remote.resolve("models/orders.yml"),"version: 2\nmodels:\n- name: orders\n  columns:\n  - name: order_date\n    dimension: {type: time}\n  metrics:\n  - {name: paid, type: simple, agg: sum, expr: amount}\n  - {name: ordered, type: simple, agg: count_distinct, expr: order_id}\n");
            command(remote,"add",".");
            command(remote,"-c","user.name=Test","-c","user.email=t@invalid","commit","-m",MAIN);
        }
        session=modeling.create(OWNER,MAIN,UUID.randomUUID());
        task="agent/"+session;
        parent=git.head(task);
        run=sessions.beginRun(session,MAIN);
    }

    protected static void command(Path dir,String... args) throws Exception {
        List<String> cmd=new ArrayList<>(List.of("git"));
        Collections.addAll(cmd,args);
        Process p=new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String log=new String(p.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(log).isZero();
    }

    protected SessionMessage.ToolCall create(String id,String sha) {
        return new SessionMessage.ToolCall(id,TOOL,json.writeValueAsString(Map.of("expectedSha",sha,
                "changes",List.of(Map.of("path",FILE,"op","create","content","metrics: [{name: rate, type: ratio, numerator: paid, denominator: ordered}]\n")))));
    }
    protected SessionMessage invoke(SessionMessage.ToolCall call) {
        int seq=sessions.append(run,SessionMessage.assistant("",List.of(call)));
        return invokeEdit(run, seq, call);
    }

    protected SessionMessage invokeEdit(String runId, int seq, SessionMessage.ToolCall call) {
        // 使用原运行、消息序号和调用参数核对编辑回执。
        return tools.invoke(editor.callback(), runId, seq, call, List.of(), 0, () -> {});
    }

}
