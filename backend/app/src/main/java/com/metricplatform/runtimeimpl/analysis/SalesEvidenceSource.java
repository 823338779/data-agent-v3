package com.metricplatform.runtimeimpl.analysis;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 账号可访问的指标定义和同一口径下两个期间的可加总分组金额。 */
public interface SalesEvidenceSource {
    record Query(String metric, LocalDate targetStart, LocalDate targetEnd, LocalDate comparisonStart,
            LocalDate comparisonEnd, List<String> path) {}
    record Row(String group, String current, String previous, String nextDimension, String source) {}

    Map<String, String> definitions(UUID userId);
    List<Row> query(UUID userId, Query query);
}
