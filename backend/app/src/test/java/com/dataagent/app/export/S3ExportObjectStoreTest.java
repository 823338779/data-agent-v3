package com.dataagent.app.export;

import com.dataagent.model.config.ExportStorageProperties;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ExportObjectStoreTest {

    @Test
    void putBytesGetStreamAndDeletePrefixOperateOnConfiguredBucket() throws IOException {
        ExportObjectStoreS3Stub stub = new ExportObjectStoreS3Stub();
        ExportStorageProperties properties = new ExportStorageProperties();
        properties.setBucket("data-agent-exports");
        properties.setEndpoint("http://127.0.0.1:9000");
        properties.setPathStyleAccess(true);

        S3ExportObjectStore store = new S3ExportObjectStore(stub.client(), null, properties);
        byte[] payload = "col1,col2\n1,2\n".getBytes(StandardCharsets.UTF_8);
        store.putBytes("raw/job-1/part-0001.csv", payload, "text/csv");

        assertEquals("data-agent-exports", stub.lastBucket);
        assertArrayEquals(payload, store.getStream("raw/job-1/part-0001.csv").readAllBytes());

        store.deletePrefix("raw/job-1/");
        assertTrue(stub.objects.isEmpty());
    }

}
