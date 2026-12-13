package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.FeishuDocumentRef;
import java.util.concurrent.atomic.AtomicInteger;

public final class TestFeishuDocumentClient extends FeishuDocumentClient {
    public String content = "第一行\n第二行\n";
    public FeishuReadException failure;
    public String deniedId;
    public final AtomicInteger reads = new AtomicInteger();
    int titleReads;

    public TestFeishuDocumentClient() {
        super("test", "test");
    }

    @Override
    public FeishuDocumentRef resolve(String url) {
        return new FeishuDocumentRef(url, "docA");
    }

    @Override
    public String readMarkdown(String documentId) {
        reads.incrementAndGet();
        if (documentId.equals(deniedId)) {
            throw new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        }
        if (failure != null) {
            throw failure;
        }
        return content;
    }

    @Override
    public String readTitle(String documentId) {
        titleReads++;
        return "指标定义";
    }
}
