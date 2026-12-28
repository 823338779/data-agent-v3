package com.dataagent.tool.ods;

import com.dataagent.model.ods.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import tools.jackson.databind.json.JsonMapper;

public class OdsReceiptWriter {
    static final int MAX_BYTES = 65536;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public String success(OdsBinding source, Instant readAt, Object data) {
        Map<String, String> origin = Map.of("name", source.name(), "schema", source.schema());
        String full = envelope(origin, readAt, data);
        if (full != null) return full;
        if (data instanceof OdsQueryResult query) {
            return largestPrefix(query.rows().size(), n -> envelope(origin, readAt, new OdsQueryResult(
                    query.columns(), query.rows().subList(0, n), n, true, "BYTE_LIMIT")));
        }
        if (data instanceof OdsPage<?> page) {
            return largestPrefix(page.items().size(), n -> envelope(origin, readAt, prefix(page, n)));
        }
        if (data instanceof OdsTableDetail detail) {
            int size = detail.columns().items().size();
            return largestPrefix(size, n -> envelope(origin, readAt, new OdsTableDetail(
                    detail.table(), prefix(detail.columns(), n), detail.keyModel(), detail.keyColumns(),
                    detail.partitionKey(), detail.distributionKey(), null,
                    detail.ddl() == null ? detail.ddlNote() : "建表语句超出长度限制，已省略")));
        }
        throw tooLarge();
    }

    private <T> OdsPage<T> prefix(OdsPage<T> page, int n) {
        if (n == page.items().size()) return page;
        return new OdsPage<>(page.items().subList(0, n), page.offset(), page.offset() + n);
    }

    private String largestPrefix(int size, IntFunction<String> encode) {
        int low = size == 0 ? 0 : 1;
        int high = size;
        String best = null;
        while (low <= high) {
            int n = (low + high) / 2;
            String prefix = encode.apply(n);
            if (prefix == null) {
                high = n - 1;
            } else {
                best = prefix;
                low = n + 1;
            }
        }
        if (best == null) throw tooLarge();
        return best;
    }

    private String envelope(Map<String, String> source, Instant at, Object data) {
        byte[] bytes = JSON.writeValueAsBytes(Map.of("source", source, "readAt", at.toString(), "data", data));
        return bytes.length <= MAX_BYTES ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    public String error(String code, String message) {
        byte[] bytes = JSON.writeValueAsBytes(Map.of("code", code, "message", message));
        if (bytes.length <= MAX_BYTES) return new String(bytes, StandardCharsets.UTF_8);
        return "{\"code\":\"ODS_RESULT_TOO_LARGE\",\"message\":\"请缩小查询范围\"}";
    }

    static int rowSize(List<Object> row) {
        return JSON.writeValueAsBytes(row).length;
    }

    static OdsException tooLarge() {
        return new OdsException("ODS_RESULT_TOO_LARGE", "单项结果过大，请减少查询字段或缩短字段内容");
    }
}
