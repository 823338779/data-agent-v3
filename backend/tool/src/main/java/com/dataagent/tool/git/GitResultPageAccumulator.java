package com.dataagent.tool.git;

import static com.dataagent.tool.git.GitRepository.invalid;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.util.*;

final class GitResultPageAccumulator {
    final int offset, pageSize;
    List<Map<String, Object>> items = new ArrayList<>();
    int matchedItemCount, estimatedResponseBytes;
    boolean hasMore;

    GitResultPageAccumulator(int offset, int pageSize) {
        if (offset < 0) throw invalid("offset 必须为非负整数");
        this.offset = offset;
        this.pageSize = pageSize;
    }

    GitResultPageAccumulator(GitResultPageAccumulator other) {
        this(other.offset, other.pageSize);
        copyFrom(other);
        items = new ArrayList<>(other.items);
    }

    void copyFrom(GitResultPageAccumulator other) {
        matchedItemCount = other.matchedItemCount;
        estimatedResponseBytes = other.estimatedResponseBytes;
        hasMore = other.hasMore;
        items = other.items;
    }

    void add(Map<String, Object> row) {
        if (matchedItemCount++ < offset) return;
        int cost = 80;
        for (Object value : row.values()) cost += JsonStringEncoder.getInstance().quoteAsUTF8(value.toString()).length;
        if (items.size() == pageSize || !items.isEmpty() && estimatedResponseBytes + cost > GitText.MAX_RESPONSE_BYTES) {
            hasMore = true;
            return;
        }
        items.add(row);
        estimatedResponseBytes += cost;
    }

    Map<String, Object> data(String field) {
        if (offset > matchedItemCount) throw invalid("offset 超出结果范围");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(field, items);
        data.put("nextOffset", hasMore ? offset + items.size() : null);
        return data;
    }
}
