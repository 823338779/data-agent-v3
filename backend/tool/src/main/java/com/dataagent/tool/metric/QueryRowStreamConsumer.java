package com.dataagent.tool.metric;

import com.dataagent.model.metric.QueryColumnMetadata;
import java.io.IOException;
import java.util.List;

public interface QueryRowStreamConsumer {
    void onColumns(List<QueryColumnMetadata> columns) throws IOException;

    void onRow(List<String> values) throws IOException;
}
