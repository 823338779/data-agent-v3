package com.datagent.tool.git;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ModelFileEditsTest extends ModelingGitRepositoryTest {
    static final String EXTRA = "models/other.yaml", STAMP = "2026-12-01T00:00:00Z";
    private static final ModelFileEdits.Change REPLACE = new ModelFileEdits.Change("replace", MODEL, null,"version: 2","version: 3");
    private static final ModelFileEdits.Change CREATE = new ModelFileEdits.Change("create", EXTRA,"metrics: []\n",null,null);

    @Test void batchPreservesBytesAndHasOneReproducibleCommit() throws Exception {
        ModelFileEdits.Candidate candidate = ModelFileEdits.prepare(repository.snapshot(binding,original),List.of(REPLACE,CREATE),STAMP,ID);
        ModelingGitRepository other = new ModelingGitRepository(remote.toString(),work.resolve("fresh"));
        assertThat(ModelFileEdits.prepare(other.snapshot(binding,original),List.of(REPLACE,CREATE),STAMP,ID)).isEqualTo(candidate);
        assertThat(repository.head(binding.taskBranch())).isEqualTo(original);
        repository.push(binding,original,candidate.sha());
        assertThat(git(remote,"rev-parse",candidate.sha()+"^")).isEqualTo(original);
        assertThat(repository.snapshot(binding,null).read(MODEL,0).content()).isEqualTo(TEXT.replace("2","3"));
    }

    @Test void linkAndGitlinkPathsCannotBecomeYamlWriteTargets() throws Exception {
        // 用索引构造链接与子模块条目，测试不依赖宿主文件系统的符号链接权限。
        String blob = git(seed,"rev-parse","HEAD:"+MODEL);
        git(seed,"update-index","--add","--cacheinfo","120000",blob,"models/link.yaml");
        git(seed,"update-index","--add","--cacheinfo","160000",original,"models/module");
        git(seed,"commit","-m",USER);
        git(seed,"push",remote.toString(),"HEAD:refs/heads/"+binding.taskBranch());
        String current = repository.head(binding.taskBranch());
        for (String path : List.of("models/link.yaml", "models/link.yaml/nested.yml", "models/module/nested.yml")) {
            ModelFileEdits.Change change = new ModelFileEdits.Change("create",path,"version: 2",null,null);
            assertThatThrownBy(() -> ModelFileEdits.prepare(repository.snapshot(binding,current),List.of(change),STAMP,ID))
                    .isInstanceOf(com.datagent.tool.AgentTool.InputError.class);
        }
        assertThat(repository.head(binding.taskBranch())).isEqualTo(current);
    }

    @Test void invalidSecondChangeRejectsEntireBatch() {
        for (ModelFileEdits.Change bad : List.of(new ModelFileEdits.Change("create",EXTRA,"x: [",null,null),
                new ModelFileEdits.Change("create","models/../x.yml","x: 1",null,null),
                new ModelFileEdits.Change("create","models/x.sql","x: 1",null,null),
                new ModelFileEdits.Change("create",MODEL,"x: 1",null,null),
                new ModelFileEdits.Change("replace",MODEL,null,"","x"),
                new ModelFileEdits.Change("replace",MODEL,null,"\r\n","x"),
                new ModelFileEdits.Change("replace",MODEL,null,"missing","x"))) {
            assertThatThrownBy(() -> ModelFileEdits.prepare(repository.snapshot(binding,original),List.of(REPLACE,bad),STAMP,ID))
                    .isInstanceOf(RuntimeException.class);
            assertThat(repository.head(binding.taskBranch())).isEqualTo(original);
        }
    }
}
