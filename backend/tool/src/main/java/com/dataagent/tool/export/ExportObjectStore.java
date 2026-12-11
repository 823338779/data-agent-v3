package com.dataagent.tool.export;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/** 导出原始数据、排版脚本与最终产物的对象存储访问接口。 */
public interface ExportObjectStore {

    void putBytes(String objectKey, byte[] content, String contentType) throws IOException;

    void putStream(String objectKey, InputStream stream, long contentLength, String contentType) throws IOException;

    InputStream getStream(String objectKey) throws IOException;

    byte[] getBytes(String objectKey) throws IOException;

    default boolean objectExists(String objectKey) {
        return true;
    }

    Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl);

    void deletePrefix(String prefix);
}
