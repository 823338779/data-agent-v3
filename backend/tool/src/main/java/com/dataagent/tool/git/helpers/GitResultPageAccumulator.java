package com.dataagent.tool.git.helpers;

import static com.dataagent.tool.git.helpers.GitRepositorySnapshot.invalid;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.util.*;

final class GitResultPageAccumulator<T> {
    final int offset, pageSize;
    List<T> items = new ArrayList<>();
    int matchedItemCount, estimatedResponseBytes;
    boolean hasMore;

    GitResultPageAccumulator(int offset, int pageSize) {
        if (offset < 0) throw invalid("offset 必须为非负整数");
        this.offset = offset;
        this.pageSize = pageSize;
    }

    GitResultPageAccumulator(GitResultPageAccumulator<T> other) {
        this(other.offset, other.pageSize);
        copyFrom(other);
        items = new ArrayList<>(other.items);
    }

    void copyFrom(GitResultPageAccumulator<T> other) {
        matchedItemCount = other.matchedItemCount;
        estimatedResponseBytes = other.estimatedResponseBytes;
        hasMore = other.hasMore;
        items = other.items;
    }

    void add(T row, String... values) {
        if (matchedItemCount++ < offset) return;
        int cost = 80;
        for (String value : values) {
            if (value != null) cost += JsonStringEncoder.getInstance().quoteAsUTF8(value).length;
        }
        if (items.size() == pageSize || !items.isEmpty() && estimatedResponseBytes + cost > GitText.MAX_RESPONSE_BYTES) {
            hasMore = true;
            return;
        }
        items.add(row);
        estimatedResponseBytes += cost;
    }

    Integer nextOffset() {
        if (offset > matchedItemCount) throw invalid("offset 超出结果范围");
        return hasMore ? offset + items.size() : null;
    }
}
