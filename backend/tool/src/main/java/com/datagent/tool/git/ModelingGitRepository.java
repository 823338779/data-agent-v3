package com.datagent.tool.git;

import java.nio.charset.StandardCharsets;
import com.datagent.persistence.SessionStore.Binding;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import static com.datagent.tool.git.GitRepositoryFiles.git;
import static com.datagent.tool.git.GitRepositoryFiles.modelingRemote;

/** 通过固定的 Git 远端读写任务引用。对象缓存只存可重建的 Git 对象。 */
@Component
public class ModelingGitRepository {
    static final String HEADS = "refs/heads/", END = "--", EMPTY = "", PUSH = "push", LEASE = "--force-with-lease=";
    private static final String LS_REMOTE = "ls-remote", HEADS_ONLY = "--heads", TAB = "\t", FETCH = "fetch",
            CHECK = "check-ref-format", INIT = "init", BARE = "--bare", NO_TAGS = "--no-tags",
            NO_FETCH_HEAD = "--no-write-fetch-head", FORMAT = "--object-format=", SHA1 = "sha1", SHA256 = "sha256";
    static final Pattern HASH = Pattern.compile("[0-9a-f]{40}(?:[0-9a-f]{24})?");
    /** 后端部署独占的仓库配置和缓存目录。 */
    private final String repository;
    private final Path cache;

    public ModelingGitRepository(@Value("${agent.modeling.git.repository:}") String repository,
            @Value("${agent.modeling.git.cache:${java.io.tmpdir}/data-agent-models}") Path cache) {
        this.repository = repository;
        this.cache = cache.toAbsolutePath().normalize();
    }

    public String repository() {
        if (repository.isBlank()) throw new IllegalStateException("尚未配置建模仓库");
        return repository;
    }

    private Path directory(Path path) {
        try { return Files.createDirectories(path); }
        catch (IOException e) { throw new IllegalStateException("无法创建建模对象缓存", e); }
    }

    public List<String> branches() {
        return GitRepositoryFiles.branches(directory(cache), repository());
    }

    public String head(String branch) {
        // 完整引用校验后才交给远端匹配，避免分支名成为参数或通配表达式。
        String ref = HEADS + branch;
        git(directory(cache), CHECK, ref);
        String row = modelingRemote(cache, LS_REMOTE, HEADS_ONLY, END, repository(), ref).strip();
        if (row.isEmpty()) return null;
        String[] parts = row.split(TAB, 2);
        if (parts.length != 2 || !parts[1].equals(ref) || !HASH.matcher(parts[0]).matches())
            throw new IllegalStateException("远端引用不明确");
        return parts[0];
    }

    synchronized Path fetch(String branch, String sha) {
        if (sha == null || !HASH.matcher(sha).matches()) throw new IllegalArgumentException("提交号无效");
        String format = sha.length() == 40 ? SHA1 : SHA256;
        Path objects = directory(cache.resolve(format));
        if (!Files.exists(objects.resolve("HEAD"))) git(objects, INIT, BARE, FORMAT + format);
        modelingRemote(objects, FETCH, NO_TAGS, NO_FETCH_HEAD, END, repository(), HEADS + branch);
        return objects;
    }

    synchronized Path objectsFor(String branch, String sha) {
        // 已核实的远端头对应不可变对象，节点重启或首次读取时才重新获取。
        Path objects = cache.resolve(sha.length() == 40 ? SHA1 : SHA256);
        if (Files.exists(objects.resolve("HEAD")) && hasCommit(objects, sha)) return objects;
        objects = fetch(branch, sha);
        if (!hasCommit(objects, sha)) throw new IllegalStateException("获取期间远端版本已变化");
        return objects;
    }

    private static boolean hasCommit(Path objects, String sha) {
        String type = GitRepositoryFiles.command(objects, Map.of(), (sha + "\n").getBytes(StandardCharsets.US_ASCII),
                "cat-file", "--batch-check=%(objecttype)").strip();
        return "commit".equals(type);
    }

    public void checkBinding(Binding binding) {
        if (!repository().equals(binding.repository())) throw new IllegalStateException("会话仓库与当前部署配置不一致");
    }

    public GitRepositoryFiles.Snapshot snapshot(Binding binding, String requestedSha) {
        checkBinding(binding);
        String observed = head(binding.taskBranch());
        if (observed == null) throw new IllegalStateException("远程任务分支已删除");
        Path objects = objectsFor(binding.taskBranch(), observed);
        String selected = requestedSha == null ? observed : requestedSha;
        // 缓存可含其他任务对象，显式版本只能来自本分支历史。
        if (!HASH.matcher(selected).matches() || !contains(objects, observed, selected))
            throw new IllegalArgumentException("提交不属于此任务分支");
        return new GitRepositoryFiles.Snapshot(objects, selected);
    }

    static boolean contains(Path objects, String head, String ancestor) {
        if (head.equals(ancestor)) return true;
        // 从候选历史扣除当前分支历史，可同时处理没有共同祖先的强制改写。
        return hasCommit(objects, ancestor) && git(objects, "rev-list", "--max-count=1", ancestor, "--not", head).isBlank();
    }

    public void push(Binding binding,String parent,String candidate) {
        checkBinding(binding);
        if (!HASH.matcher(parent).matches() || !HASH.matcher(candidate).matches()) throw new IllegalArgumentException("提交号无效");
        Path objects = directory(cache.resolve(parent.length() == 40 ? SHA1 : SHA256));
        // rev-list 的完整父列表必须只有一项；lease 原子校验分支仍指向本次父提交。
        String lineage = git(objects,"rev-list","--parents","-n","1",candidate).strip();
        if (!lineage.equals(candidate + " " + parent)) throw new IllegalStateException("候选提交的父版本不符");
        String ref = HEADS + binding.taskBranch();
        modelingRemote(objects,PUSH,LEASE+ref+":"+parent,END,repository,candidate+":"+ref);
    }

    /** 创建键对应的远端名称已经指向其他提交。 */
    public static final class BranchConflict extends RuntimeException {
        public BranchConflict() { super("同名任务分支已存在，请重新创建建模会话"); }
    }

    public void createBranch(Binding binding) {
        checkBinding(binding);
        String observed = head(binding.taskBranch());
        if (binding.baseSha().equals(observed)) return;
        if (observed != null) throw new BranchConflict();
        Path objects = fetch(binding.baseBranch(), binding.baseSha());
        String ref = HEADS + binding.taskBranch();
        try {
            modelingRemote(objects, PUSH, LEASE + ref + ":", END, repository, binding.baseSha() + ":" + ref);
        } catch (IllegalStateException ambiguous) {
            String actual = head(binding.taskBranch());
            if (actual == null) throw ambiguous;
            if (!binding.baseSha().equals(actual)) throw new BranchConflict();
        }
    }
}
