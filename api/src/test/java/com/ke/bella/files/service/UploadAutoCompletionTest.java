package com.ke.bella.files.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;

import com.ke.bella.files.api.UploadController;
import com.ke.bella.files.configuration.BucketConfig;
import com.ke.bella.files.db.repo.FileUploadRepo;
import com.ke.bella.files.db.tables.pojos.FileDB;
import com.ke.bella.files.db.tables.pojos.FileUploadDB;
import com.ke.bella.files.protocol.OpenAIFile;
import com.ke.bella.files.protocol.UploadException;
import com.ke.bella.files.protocol.UploadOps.CreateUploadOp;
import com.ke.bella.files.protocol.UploadOps.UploadPartOp;
import com.ke.bella.files.protocol.UploadPart;
import com.ke.bella.files.service.lock.FileUniquenessLock;
import com.ke.bella.files.service.storage.StoragePart;
import com.ke.bella.files.service.storage.StorageService;
import com.ke.bella.openapi.BellaContext;
import com.ke.bella.openapi.Operator;

public class UploadAutoCompletionTest {
    private static final String ID = "upload-1";
    private static final String SPACE = "sp-a";
    private static final long MIN = UploadService.PART_SIZE_MIN;
    private static final long MAX = 4 * MIN;

    private final UploadService service = new UploadService();
    private final UploadController controller = new UploadController();
    private final FileUploadRepo repo = mock(FileUploadRepo.class);
    private final StorageService storage = mock(StorageService.class);
    private final FileService files = mock(FileService.class);
    private final FileUploadDB row = new FileUploadDB();
    private final FileDB fileDB = new FileDB();
    private final OpenAIFile file = OpenAIFile.builder().id("file-1").bytes(11L).build();
    private final ConcurrentSkipListMap<Integer, StoragePart> uploadedParts = new ConcurrentSkipListMap<>();
    private final CountDownLatch completionRequested = new CountDownLatch(1);
    private FileUniquenessLock fileLock;

    @Before
    public void setup() throws Exception {
        setOperator();
        ReflectionTestUtils.setField(controller, "uploadService", service);
        fileLock = mock(FileUniquenessLock.class);
        ReentrantReadWriteLock sessionLock = new ReentrantReadWriteLock();
        when(fileLock.executeWithUploadLock(eq(ID), anyBoolean(), any())).thenAnswer(call -> {
            boolean exclusive = call.getArgument(1);
            Lock lock = exclusive ? sessionLock.writeLock() : sessionLock.readLock();
            if(exclusive) {
                completionRequested.countDown();
            }
            lock.lock();
            try {
                return ((Supplier<?>) call.getArgument(2)).get();
            } finally {
                lock.unlock();
            }
        });
        when(fileLock.executeWithLock(anyString(), anyString(), anyString(), anyLong(), any()))
                .thenAnswer(call -> {
                    synchronized (fileLock) {
                        return ((Supplier<?>) call.getArgument(4)).get();
                    }
                });
        BucketConfig buckets = new BucketConfig();
        buckets.setPrivateBucket("bucket");
        ReflectionTestUtils.setField(service, "fileUploadRepo", repo);
        ReflectionTestUtils.setField(service, "storageService", storage);
        ReflectionTestUtils.setField(service, "fileService", files);
        ReflectionTestUtils.setField(service, "bucketConfig", buckets);
        ReflectionTestUtils.setField(service, "fileUniquenessLock", fileLock);
        ReflectionTestUtils.setField(service, "maxBytes", MAX);
        ReflectionTestUtils.setField(service, "sessionTtlHours", 24L);
        row.setUploadId(ID);
        row.setSpaceCode(SPACE);
        row.setAkCode("original-ak");
        row.setAncestorId("");
        row.setFilename("a.txt");
        row.setPurpose("assistants");
        row.setFileId("file-1");
        row.setBucket("bucket");
        row.setPath("target");
        row.setStorageUploadId("multipart");
        row.setDeclaredBytes(UploadService.UNDECLARED_BYTES);
        row.setAutoComplete(true);
        row.setUploadedParts(0);
        row.setStatus("PENDING");
        row.setCtime(LocalDateTime.now());
        row.setMtime(LocalDateTime.now());
        row.setExpiresAt(LocalDateTime.now().plusHours(1));
        when(repo.queryByUploadId(ID)).thenAnswer(call -> {
            synchronized (row) {
                return new FileUploadDB(row);
            }
        });
        doAnswer(call -> {
            synchronized (row) {
                row.setUploadedParts((row.getUploadedParts() == null ? 0 : row.getUploadedParts()) + 1);
            }
            return null;
        }).when(repo).incrementUploadedParts(ID);
        when(repo.recordCompletionMetadata(eq(ID), anyInt(), anyLong())).thenAnswer(call -> {
            row.setExpectedParts(call.getArgument(1));
            row.setExpectedBytes(call.getArgument(2));
            return true;
        });
        when(repo.startCompletion(eq(ID), any(), any())).thenAnswer(call -> {
            synchronized (row) {
                if(!"PENDING".equals(row.getStatus())
                        || !java.util.Objects.equals(row.getExpectedParts(), call.getArgument(1))
                        || !java.util.Objects.equals(row.getExpectedBytes(), call.getArgument(2))) {
                    return false;
                }
                row.setStatus("COMPLETING");
                return true;
            }
        });
        when(repo.casStatus(eq(ID), eq("PENDING"), anyString())).thenAnswer(call -> {
            if(!"PENDING".equals(row.getStatus())) {
                return false;
            }
            row.setStatus(call.getArgument(2));
            return true;
        });
        doAnswer(call -> {
            row.setStatus("COMPLETED");
            return null;
        }).when(repo).bindFileId(ID, "file-1");
        when(storage.uploadPart(eq("bucket"), eq("target"), eq("multipart"), anyInt(), any(), anyLong())).thenAnswer(call -> {
            int number = call.getArgument(3);
            long size = call.getArgument(5);
            String etag = "etag-" + number + "-" + size;
            uploadedParts.put(number, new StoragePart(number, size, etag));
            return etag;
        });
        when(storage.listParts("bucket", "target", "multipart")).thenAnswer(call -> new ArrayList<>(uploadedParts.descendingMap().values()));
        when(storage.objectSize("bucket", "target")).thenAnswer(call -> uploadedParts.values().stream().mapToLong(StoragePart::getSize).sum());
        when(files.createFileWithId(eq(SPACE), eq("file-1"), eq("bucket"), eq("target"), eq("a.txt"), anyLong(), eq("assistants"),
                isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(FileService.FileUploadContext.builder().fileDB(fileDB).build());
        when(files.finalizeFileUpload(fileDB, null)).thenReturn(file);
        when(files.getFile("file-1")).thenReturn(file);
    }

    private void setOperator() {
        BellaContext.setOperator(Operator.builder().userId(1L).spaceCode("sp-b").managerAk("current-ak").build());
    }

    @After
    public void cleanup() {
        BellaContext.clearAll();
    }

    @Test
    public void createDefaultsToManualAndPersistsOptIn() {
        when(repo.insert(any())).thenAnswer(call -> {
            FileUploadDB inserted = call.getArgument(0);
            inserted.setCtime(LocalDateTime.now());
            return inserted;
        });
        CreateUploadOp op = new CreateUploadOp();
        op.setFilename("a.txt");
        op.setPurpose("assistants");
        assertEquals("pending", service.create(op).getStatus());
        verify(repo).insert(argThat(inserted -> Boolean.FALSE.equals(inserted.getAutoComplete())));
        op.setAutoComplete(true);
        assertEquals("pending", service.create(op).getStatus());
        verify(repo).insert(argThat(inserted -> Boolean.TRUE.equals(inserted.getAutoComplete())));
    }

    @Test
    public void manualUploadStaysPendingAndRecordsCompletionMetadata() {
        row.setAutoComplete(false);
        assertNull(metadata(1, 11L, 1, 11L).getUpload());
        assertEquals(Integer.valueOf(1), row.getExpectedParts());
        assertEquals(Long.valueOf(11L), row.getExpectedBytes());
        assertEquals("invalid_completion_metadata", assertThrows(UploadException.class,
                () -> upload(1, 11L, 1, null)).getErrorCode());
        verify(repo).recordCompletionMetadata(ID, 1, 11L);
        verify(storage, never()).listParts(anyString(), anyString(), anyString());
        assertEquals("pending", service.get(ID).getStatus());
        assertSame(file, service.complete(ID, null).getFile());
    }

    @Test
    public void validatesCompletionMetadataBeforeWriting() {
        assertRejected(0, 0, 11L);
        assertRejected(1, null, 11L);
        assertRejected(1, 1, null);
        assertRejected(1, UploadPartOp.MAX_PARTS + 1, 11L);
        assertRejected(1, 1, 0L);
        assertRejected(1, 1, MAX + 1);
        row.setDeclaredBytes(12L);
        assertRejected(1, 1, 11L);
        verifyNoInteractions(storage);
        assertNull(row.getExpectedParts());
        assertEquals("pending", service.get(ID).getStatus());
    }

    @Test
    public void incompleteCompletionMetadataDoesNotPersist() {
        assertEquals("invalid_completion_metadata",
                assertThrows(UploadException.class, () -> upload(1, 11L, 2, null)).getErrorCode());
        verify(repo, never()).recordCompletionMetadata(anyString(), anyInt(), anyLong());
        assertNull(row.getExpectedParts());
        assertNull(row.getExpectedBytes());
    }

    @Test
    public void automaticallyCompletesAndRejectsPartRetryAfterCompletion() {
        UploadPart completedPart = metadata(1, 11L, 1, 11L);
        assertEquals("completed", completedPart.getUploadStatus());
        assertSame(file, service.get(ID).getFile());
        assertEquals("completed", service.get(ID).getStatus());
        assertEquals(controller.complete(ID, null), completedPart.getUpload());
        assertSame(file, completedPart.getUpload().getFile());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> metadata(1, 11L, 1, 11L)).getErrorCode());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> metadata(1, 11L, 1, 12L)).getErrorCode());
        assertEquals(Long.valueOf(11L), row.getExpectedBytes());
        verify(storage).uploadPart(eq("bucket"), eq("target"), eq("multipart"), eq(1), any(), eq(11L));
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        verify(repo).bindFileId(ID, "file-1");
        assertEquals("upload_completed", assertThrows(UploadException.class, () -> service.cancel(ID)).getErrorCode());
    }

    @Test
    public void firstPartCanDeclareMetadataAndLaterPartsCompleteInOrder() {
        metadata(1, MIN, 3, 2 * MIN + 7L);
        metadata(1, MIN, 3, 2 * MIN + 7L);
        UploadPart ignored = metadata(1, MIN, 3, 2 * MIN + 8L);
        assertEquals("pending", ignored.getUploadStatus());
        assertEquals(Integer.valueOf(3), row.getExpectedParts());
        assertEquals(Long.valueOf(2 * MIN + 7L), row.getExpectedBytes());
        assertNull(send(2, MIN).getUpload());
        assertEquals("pending", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        metadata(3, 7L, 3, 2 * MIN + 7L);
        verify(repo).recordCompletionMetadata(ID, 3, 2 * MIN + 7L);
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), argThat(parts ->
                parts.get(0).getPartNumber() == 1 && parts.get(1).getPartNumber() == 2 && parts.get(2).getPartNumber() == 3));
        assertEquals("completed", service.get(ID).getStatus());
    }

    @Test
    public void partsUploadedOutOfOrderTriggerOneCompletionAttempt() {
        metadata(3, 7L, 3, 2 * MIN + 7L);
        assertNull(send(2, MIN).getUpload());
        verify(storage, never()).listParts(anyString(), anyString(), anyString());
        assertEquals(1L, completionRequested.getCount());

        UploadPart first = send(1, MIN);

        assertEquals("completed", first.getUploadStatus());
        assertNotNull(first.getUpload());
        verify(storage).listParts("bucket", "target", "multipart");
        assertEquals("completed", service.get(ID).getStatus());
    }

    @Test
    public void repeatedPartUploadsDoNotFinishBeforeEveryPartExists() {
        row.setExpectedParts(2);
        row.setExpectedBytes(MIN + 7L);
        assertEquals("pending", send(1, MIN).getUploadStatus());
        UploadPart retry = send(1, MIN);

        assertEquals("pending", retry.getUploadStatus());
        assertNull(retry.getUpload());
        assertEquals("pending", service.get(ID).getStatus());
        assertEquals("completed", send(2, 7L).getUploadStatus());
    }

    @Test
    public void cancelTakesTheExclusiveUploadLock() {
        assertEquals("cancelled", service.cancel(ID).getStatus());

        verify(fileLock).executeWithUploadLock(eq(ID), eq(true), any());
    }

    @Test
    public void wrongPartSizesReturnSameErrorUntilAReplacementMakesThemValid() {
        send(1, 1L);
        assertSameCompletionError(() -> metadata(2, 7L, 2, MIN + 7L), "invalid_parts", 400);
        assertEquals("pending", service.get(ID).getStatus());
        assertSameCompletionError(() -> send(1, MIN + 1), "invalid_parts", 400);
        assertEquals("pending", service.get(ID).getStatus());
        send(1, MIN);
        assertEquals("completed", service.get(ID).getStatus());
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
    }

    @Test
    public void extraPartsBlockBothCompletionPathsEvenWhenBytesMatch() {
        send(1, MIN);
        send(3, 1L);
        assertSameCompletionError(() -> metadata(2, MIN, 2, 2 * MIN + 1L), "invalid_parts", 400);
        assertEquals("pending", service.get(ID).getStatus());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).bindFileId(ID, "file-1");
    }

    @Test
    public void manualCompletionDoesNotWinMetadataRace() {
        send(1, 11L);
        doAnswer(call -> {
            row.setExpectedParts(2);
            row.setExpectedBytes(12L);
            return false;
        }).when(repo).startCompletion(eq(ID), isNull(), isNull());

        assertEquals("upload_completing", assertThrows(UploadException.class, () -> service.complete(ID, null)).getErrorCode());
        assertEquals("pending", service.get(ID).getStatus());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).bindFileId(ID, "file-1");
    }

    @Test
    public void automaticCompletionConflictReturnsUploadedPartDetails() {
        when(files.exists(eq(SPACE), eq(""), eq("a.txt"))).thenReturn(true);

        UploadException error = assertThrows(UploadException.class, () -> metadata(1, 11L, 1, 11L));

        assertEquals("file_already_exists", error.getErrorCode());
        assertNotNull(error.getPart());
        assertEquals(Integer.valueOf(1), error.getPart().getPartNumber());
        assertEquals("pending", error.getUploadStatus());
    }

    @Test
    public void manualCompletionCannotBypassExpectedBytesWhenBytesWereNotDeclared() {
        assertSameCompletionError(() -> metadata(1, 101L, 1, 100L), "invalid_parts", 400);
        assertEquals("pending", service.get(ID).getStatus());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).bindFileId(ID, "file-1");

        doThrow(new IllegalStateException("temporary listing failure"))
                .doAnswer(call -> new ArrayList<>(uploadedParts.values()))
                .when(storage).listParts("bucket", "target", "multipart");
        UploadException error = assertThrows(UploadException.class, () -> metadata(1, 100L, 1, 100L));
        assertEquals("upload_completion_failed", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertNotNull(error.getPart());
        assertEquals("pending", service.get(ID).getStatus());
        assertEquals("completed", service.complete(ID, null).getStatus());
    }

    @Test
    public void recoveryChecksPublishedObjectSizeWithoutListingParts() {
        row.setStatus("COMPLETING");
        row.setDeclaredBytes(11L);
        row.setExpectedParts(1);
        row.setExpectedBytes(11L);
        when(storage.objectExists("bucket", "target")).thenReturn(true);
        when(storage.objectSize("bucket", "target")).thenReturn(12L, 11L);

        assertEquals("invalid_completed_size", assertThrows(UploadException.class, () -> service.complete(ID, null)).getErrorCode());
        assertEquals("completing", service.get(ID).getStatus());
        verify(repo, never()).bindFileId(ID, "file-1");
        assertEquals("completed", service.complete(ID, null).getStatus());
        verify(storage, never()).listParts(anyString(), anyString(), anyString());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
    }

    @Test
    public void recoveryDoesNotFinalizeAnExistingFileWithMismatchedBytes() {
        row.setStatus("COMPLETING");
        row.setExpectedParts(1);
        row.setExpectedBytes(11L);
        fileDB.setBytes(12L);
        when(files.getFile0("file-1")).thenReturn(fileDB);

        assertEquals("invalid_completed_size", assertThrows(UploadException.class, () -> service.complete(ID, null)).getErrorCode());
        verify(files, never()).finalizeFileUpload(fileDB, null);
        verify(repo, never()).bindFileId(ID, "file-1");
    }

    @Test
    public void metadataWriteFailureLeavesLastPartRetryable() {
        doThrow(new IllegalStateException("db unavailable")).doAnswer(call -> {
            row.setExpectedParts(1);
            row.setExpectedBytes(11L);
            return true;
        }).when(repo).recordCompletionMetadata(ID, 1, 11L);
        assertThrows(IllegalStateException.class, () -> metadata(1, 11L, 1, 11L));
        assertEquals("pending", service.get(ID).getStatus());
        metadata(1, 11L, 1, 11L);
        assertEquals("completed", service.get(ID).getStatus());
    }

    @Test
    public void completionFailureLeavesRecoverableCompletingSession() {
        doThrow(new IllegalStateException("transient storage failure")).doThrow(new IllegalStateException("still unavailable"))
                .doNothing().when(storage)
                .completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        UploadException error = assertThrows(UploadException.class, () -> metadata(1, 11L, 1, 11L));
        assertEquals("upload_completion_failed", error.getErrorCode());
        assertNotNull(error.getPart());
        assertNull(error.getPart().getUpload());
        assertEquals("completing", error.getUploadStatus());
        assertEquals("completing", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        UploadException explicitError = assertThrows(UploadException.class, () -> controller.complete(ID, null));
        assertEquals(error.getErrorCode(), explicitError.getErrorCode());
        assertEquals(error.getHttpStatus(), explicitError.getHttpStatus());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> service.cancel(ID)).getErrorCode());
        row.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        assertEquals("completed", service.complete(ID, null).getStatus());
        verify(repo).startCompletion(ID, 1, 11L);
        verify(repo).bindFileId(ID, "file-1");
    }

    @Test
    public void completeWithoutPartsKeepsSessionPending() {
        UploadException error = assertThrows(UploadException.class, () -> controller.complete(ID, null));
        assertEquals("invalid_parts", error.getErrorCode());
        assertEquals("pending", service.get(ID).getStatus());
        verify(repo, never()).startCompletion(eq(ID), any(), any());
    }

    @Test
    public void timeoutAfterObjectIsPublishedDoesNotMergeAgain() {
        when(storage.objectExists("bucket", "target")).thenReturn(false, true);
        doThrow(new IllegalStateException("request timed out")).when(storage)
                .completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        metadata(1, 11L, 1, 11L);
        assertEquals("completed", service.complete(ID, null).getStatus());
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        verify(repo).bindFileId(ID, "file-1");
    }

    @Test
    public void cancelledAndExpiredUploadsExposeStatusWithoutFile() {
        assertEquals("cancelled", service.cancel(ID).getStatus());
        assertEquals("cancelled", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> send(1, 11L)).getErrorCode());
        row.setStatus("PENDING");
        row.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        assertEquals("expired", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        assertEquals("upload_expired", assertThrows(UploadException.class, () -> metadata(1, 11L, 1, 11L)).getErrorCode());
    }

    @Test
    public void concurrentPartReplacementMergesLatestEtagAndBindsOnce() throws Exception {
        row.setExpectedParts(1);
        row.setExpectedBytes(11L);
        CyclicBarrier writes = new CyclicBarrier(2);
        when(storage.uploadPart(eq("bucket"), eq("target"), eq("multipart"), eq(1), any(), eq(10L))).thenAnswer(call -> {
            uploadedParts.put(1, new StoragePart(1, 10L, "original"));
            writes.await(5, TimeUnit.SECONDS);
            return "original";
        });
        when(storage.uploadPart(eq("bucket"), eq("target"), eq("multipart"), eq(1), any(), eq(11L))).thenAnswer(call -> {
            writes.await(5, TimeUnit.SECONDS);
            if(!completionRequested.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("completion did not start while the replacement was uploading");
            }
            uploadedParts.put(1, new StoragePart(1, 11L, "replacement"));
            return "replacement";
        });
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<UploadPart> first = workers.submit(() -> concurrentPart(10L));
            Future<UploadPart> second = workers.submit(() -> concurrentPart(11L));
            assertEquals("completed", first.get(5, TimeUnit.SECONDS).getUploadStatus());
            assertEquals("completed", second.get(5, TimeUnit.SECONDS).getUploadStatus());
        } finally {
            workers.shutdownNow();
        }
        verify(storage).listParts("bucket", "target", "multipart");
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"),
                argThat(parts -> parts.size() == 1 && "replacement".equals(parts.get(0).getEtag())));
        verify(repo).bindFileId(ID, "file-1");
        verify(files).finalizeFileUpload(fileDB, null);
    }

    private UploadPart concurrentPart(long size) {
        setOperator();
        try {
            return send(1, size);
        } finally {
            BellaContext.clearAll();
        }
    }

    private void assertSameCompletionError(ThrowingRunnable automatic, String code, int httpStatus) {
        UploadException autoError = assertThrows(UploadException.class, automatic);
        UploadException explicitError = assertThrows(UploadException.class, () -> service.complete(ID, null));
        assertEquals(code, autoError.getErrorCode());
        assertEquals(httpStatus, autoError.getHttpStatus());
        assertEquals(autoError.getErrorCode(), explicitError.getErrorCode());
        assertEquals(autoError.getHttpStatus(), explicitError.getHttpStatus());
        assertEquals(autoError.getMessage(), explicitError.getMessage());
        assertNotNull(autoError.getPart());
        assertEquals("pending", autoError.getUploadStatus());
    }

    private UploadPart metadata(int number, long size, int parts, long bytes) {
        return upload(number, size, parts, bytes);
    }

    private UploadPart send(int number, long size) {
        return upload(number, size, null, null);
    }

    private UploadPart upload(int number, long size, Integer parts, Long bytes) {
        MultipartFile data = mock(MultipartFile.class);
        when(data.getSize()).thenReturn(size);
        try {
            when(data.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
            return controller.uploadPart(ID, data, number, parts, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void assertRejected(int number, Integer parts, Long bytes) {
        assertEquals(400, assertThrows(UploadException.class,
                () -> upload(number, 11L, parts, bytes)).getHttpStatus());
    }
}
