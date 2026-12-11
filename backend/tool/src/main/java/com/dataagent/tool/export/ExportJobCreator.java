package com.dataagent.tool.export;

import com.dataagent.model.export.CreateExportJobRequest;
import java.util.UUID;

/** 工具层提交异步 Excel 导出任务的持久化回调接口。 */
public interface ExportJobCreator {

    UUID createPendingJob(CreateExportJobRequest request);
}
