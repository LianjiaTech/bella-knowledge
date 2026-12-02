package com.ke.bella.files.service.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;

import org.apache.commons.io.IOUtils;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ke.bella.files.service.FileService.InputStreamWithCharset;
import com.ke.bella.files.service.storage.config.LocalStorageConfig;

public class LocalStorageMultipartTest {
    private static final String BUCKET = "private";
    private static final String KEY = "assistants/file-123.txt";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    private LocalStorageConfig config;
    private LocalStorageService storage;

    @Before
    public void setUp() throws Exception {
        config = new LocalStorageConfig();
        config.setRootPath(folder.newFolder().getPath());
        storage = new LocalStorageService(config);
    }

    @Test
    public void replacesPartsAndPublishesOnlyAfterValidatedMerge() throws Exception {
        String uploadId = createUpload();
        put(uploadId, 2, "world");
        String oldEtag = put(uploadId, 1, "bad");
        List<StoragePart> stale = sortedParts(uploadId);
        String etag = put(uploadId, 1, "hello ");
        assertNotEquals(oldEtag, etag);
        assertEquals(etag, put(uploadId, 1, "hello "));

        storage = new LocalStorageService(config);
        assertThrows(IllegalStateException.class, () -> storage.completeMultipartUpload(BUCKET, KEY, uploadId, stale));
        assertFalse(storage.objectExists(BUCKET, KEY));
        List<StoragePart> current = sortedParts(uploadId);
        assertEquals(2, current.size());
        assertEquals(new StoragePart(1, 6L, etag), current.get(0));
        storage.completeMultipartUpload(BUCKET, KEY, uploadId, current);
        assertEquals(11L, storage.objectSize(BUCKET, KEY));
        InputStreamWithCharset result = storage.getObjectInputStream(BUCKET, KEY);
        try (InputStream input = result.getInputStream()) {
            assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), IOUtils.toByteArray(input));
        }
        assertEquals("UTF-8", result.getCharset());
    }

    @Test
    public void abortRemovesPartsWithoutPublishingObject() {
        String uploadId = createUpload();
        put(uploadId, 1, "part");
        storage.abortMultipartUpload(BUCKET, KEY, uploadId);
        storage.abortMultipartUpload(BUCKET, KEY, uploadId);
        assertFalse(storage.objectExists(BUCKET, KEY));
        assertThrows(IllegalStateException.class, () -> storage.listParts(BUCKET, KEY, uploadId));
    }

    private String createUpload() {
        return storage.createMultipartUpload(BUCKET, KEY, "text/plain", "example.txt", "UTF-8");
    }

    private List<StoragePart> sortedParts(String uploadId) {
        List<StoragePart> parts = storage.listParts(BUCKET, KEY, uploadId);
        parts.sort(Comparator.comparingInt(StoragePart::getPartNumber));
        return parts;
    }

    private String put(String uploadId, int number, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return storage.uploadPart(BUCKET, KEY, uploadId, number, new ByteArrayInputStream(bytes), bytes.length);
    }
}
