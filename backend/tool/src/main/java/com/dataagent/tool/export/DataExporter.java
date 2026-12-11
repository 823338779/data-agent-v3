package com.dataagent.tool.export;

import com.dataagent.model.export.ExportDataRequest;
import com.dataagent.model.export.ExportDataResult;
import java.io.IOException;

/** 将查询结果导出并落盘到对象存储的数据面抽象接口。 */
public interface DataExporter {

    ExportDataResult exportToStorage(ExportDataRequest request) throws IOException;
}
