package com.datagent.tool.git;

import com.datagent.persistence.SessionStore.Binding;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

/** 使用真实远端引用验证任务快照与原文编辑。 */
class ModelingGitRepositoryTest {
    static final String MASTER = "main", MODEL = "models/orders.yml", TEXT = "# 注释\r\nversion: 2\r\n";
    static final String USER = "Test", ID = UUID.randomUUID().toString();
    @TempDir Path work;
    Path seed, remote;
    ModelingGitRepository repository;
    Binding binding;
    String original;

    @BeforeEach void setup() throws Exception {
        remote = work.resolve("remote.git");
        seed = Files.createDirectory(work.resolve("seed"));
        git(work,"init","--bare",remote.toString());
        git(seed,"init","-b",MASTER);
        git(seed,"config","user.name",USER);
        git(seed,"config","user.email","test@example.invalid");
        git(seed,"config","core.autocrlf","false");
        Files.createDirectories(seed.resolve("models"));
        Files.writeString(seed.resolve(MODEL),TEXT);
        git(seed,"add",".");
        git(seed,"commit","-m",USER);
        git(seed,"push",remote.toString(),MASTER);
        original = git(seed,"rev-parse","HEAD");
        repository = new ModelingGitRepository(remote.toString(),work.resolve("cache"));
        binding = new Binding(ID, remote.toString(),MASTER,original,original,true);
        repository.createBranch(binding);
    }

    @Test void oldSnapshotIsReadableOnlyOnTaskHistory() throws Exception {
        Files.writeString(seed.resolve(MODEL),"version: 3");
        git(seed,"commit","-am",USER);
        git(seed,"push",remote.toString(),MASTER);
        String other = git(seed,"rev-parse","HEAD");
        assertThatThrownBy(() -> repository.snapshot(binding,other)).isInstanceOf(RuntimeException.class);
        git(seed,"push",remote.toString(),"HEAD:refs/heads/"+binding.taskBranch());
        assertThat(repository.snapshot(binding,original).read(MODEL,0).content()).isEqualTo(TEXT);
        assertThat(repository.snapshot(binding,null).read(MODEL,0).content()).isEqualTo("version: 3");
    }

    @Test void knownHeadReusesFetchedObjectsWithoutSecondNetworkFetch() {
        // 首次获取原始提交；之后远端头照常复核，内容读取复用完整对象。
        ModelingGitRepository observed = org.mockito.Mockito.spy(repository);
        observed.snapshot(binding,original);
        org.mockito.Mockito.clearInvocations(observed);
        observed.snapshot(binding,original);
        org.mockito.Mockito.verify(observed).head(binding.taskBranch());
        org.mockito.Mockito.verify(observed,org.mockito.Mockito.never()).fetch(binding.taskBranch(),original);
    }

    @Test void secondFilePageUsesOriginalShaAfterRemoteMoves() throws Exception {
        String content = "# 支付指标\n".repeat(900);
        Files.writeString(seed.resolve(MODEL),content);
        git(seed,"commit","-am",USER);
        git(seed,"push",remote.toString(),"HEAD:refs/heads/"+binding.taskBranch());
        var snapshot = repository.snapshot(binding,null);
        var first = snapshot.read(MODEL,0);
        assertThat(first.nextOffset()).isNotNull();
        Files.writeString(seed.resolve(MODEL),TEXT);
        git(seed,"commit","-am",USER);
        git(seed,"push",remote.toString(),"HEAD:refs/heads/"+binding.taskBranch());
        var continuation = repository.snapshot(binding,snapshot.sha).read(MODEL,first.nextOffset());
        assertThat(first.content()+continuation.content()).isEqualTo(content);
        assertThat(repository.snapshot(binding,null).read(MODEL,0).content()).isEqualTo(TEXT);
    }

    @Test void disconnectedTaskHistoryDoesNotContainOriginalCommit() throws Exception {
        // 人工改写为完全无关的根提交，缓存仍含旧对象。
        repository.snapshot(binding, original);
        git(seed,"switch","--orphan","independent");
        git(seed,"commit","--allow-empty","-m",USER);
        git(seed,"push","--force",remote.toString(),"HEAD:refs/heads/"+binding.taskBranch());
        assertThatThrownBy(() -> repository.snapshot(binding, original)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.createBranch(binding)).isInstanceOf(ModelingGitRepository.BranchConflict.class);
    }

    @Test void branchCatalogCanExceedSingleObjectMetadataLimit() throws Exception {
        // 用一笔本地 refs 事务制造超过 64 KiB 的真实 ls-remote 输出。
        Process refs = new ProcessBuilder("git","update-ref","--stdin").directory(remote.toFile()).start();
        try (var input = new java.io.BufferedWriter(new java.io.OutputStreamWriter(refs.getOutputStream(),StandardCharsets.UTF_8))) {
            for (int i=0;i<800;i++) input.write("create refs/heads/agent/"+ID+"-"+i+" "+original+"\n");
        }
        assertThat(refs.waitFor()).isZero();
        assertThat(repository.branches()).hasSize(802).contains(MASTER,binding.taskBranch());
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        Collections.addAll(command,args);
        Process proc = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String result = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(proc.waitFor()).as(result).isZero();
        return result;
    }
}
