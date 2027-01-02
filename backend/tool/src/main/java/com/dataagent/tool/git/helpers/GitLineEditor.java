package com.dataagent.tool.git.helpers;

import com.dataagent.model.git.GitLineEdit;
import com.dataagent.model.git.GitRepositoryException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GitLineEditor {
    private static final Pattern NEWLINE = Pattern.compile("\\r\\n|\\r|\\n");

    static String apply(String content, List<GitLineEdit> edits) {
        for (GitLineEdit edit : edits) {
            if (edit == null || edit.startLine() == null || edit.endLine() == null || edit.newText() == null) {
                throw new GitRepositoryException("INVALID_ARGUMENT", "每项编辑都必须提供 startLine、endLine 和 newText。");
            }
        }
        // 保留每行原始换行符，行号与 git_read 一致，文件末尾的换行不另算一行。
        List<String> lines = new ArrayList<>();
        Matcher breaks = NEWLINE.matcher(content);
        int start = 0;
        String newline = "\n";
        while (breaks.find()) {
            if (start == 0) newline = breaks.group();
            lines.add(content.substring(start, breaks.end()));
            start = breaks.end();
        }
        if (start < content.length()) lines.add(content.substring(start));
        int total = lines.size();
        // 从后往前替换，尚未处理的区间仍对应原文件行号。
        int nextStart = Integer.MAX_VALUE;
        for (GitLineEdit edit : edits.stream().sorted(Comparator.comparing(GitLineEdit::startLine).reversed()).toList()) {
            int first = edit.startLine();
            int last = edit.endLine();
            if (first < 1 || last < first - 1 || last > total) {
                throw new GitRepositoryException("INVALID_ARGUMENT", "行号超出范围，当前共 " + total + " 行，请用 git_read 核对。");
            }
            if (last >= nextStart || first == nextStart) {
                throw new GitRepositoryException("INVALID_ARGUMENT", "编辑范围重叠，请合并同一位置的编辑。");
            }
            nextStart = first;
            lines.subList(first - 1, last).clear();
            if (!edit.newText().isEmpty()) {
                lines.add(first - 1, NEWLINE.matcher(edit.newText()).replaceAll(newline));
            }
        }
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            result.append(line);
            if (!endsWithNewline(line) && (i + 1 < lines.size() || endsWithNewline(content))) {
                result.append(newline);
            }
        }
        String updated = result.toString();
        GitText.validate(updated.getBytes(StandardCharsets.UTF_8));
        return updated;
    }

    private static boolean endsWithNewline(String text) {
        return text.endsWith("\n") || text.endsWith("\r");
    }
}
