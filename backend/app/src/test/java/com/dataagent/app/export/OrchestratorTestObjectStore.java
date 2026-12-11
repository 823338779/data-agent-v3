package com.dataagent.app.export;

import com.dataagent.tool.export.ExportObjectStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class OrchestratorTestObjectStore implements ExportObjectStore {
    final Map<String, byte[]> objects = new LinkedHashMap<>();

    @Override
    public void putBytes(String objectKey, byte[] content, String contentType) {
        objects.put(objectKey, content.clone());
    }

    @Override
    public void putStream(String objectKey, InputStream stream, long contentLength, String contentType) throws IOException {
        objects.put(objectKey, stream.readAllBytes());
    }

    @Override
    public InputStream getStream(String objectKey) {
        return new ByteArrayInputStream(objects.get(objectKey));
    }

    @Override
    public byte[] getBytes(String objectKey) {
        return objects.get(objectKey);
    }

    @Override
    public boolean objectExists(String objectKey) {
        return objects.containsKey(objectKey);
    }

    @Override
    public Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl) {
        return Optional.empty();
    }

    @Override
    public void deletePrefix(String prefix) {
        objects.keySet().removeIf(key -> key.startsWith(prefix));
    }
}
