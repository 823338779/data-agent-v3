package com.dataagent.model.export;

/** Excel 异步导出任务的生命周期状态。 */
public enum ExportJobStatus {
    PENDING,
    EXPORTING_DATA,
    FORMATTING,
    SUCCEEDED,
    FAILED,
    EXPIRED
}
