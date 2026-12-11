package com.dataagent.model.export;

/** 全量导出时的取数策略：默认单次流式直拉，也支持游标键或分区切片兜底。 */
public enum ExportFetchMode {
    SINGLE,
    KEYSET,
    PARTITION
}
