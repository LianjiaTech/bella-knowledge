package com.ke.bella.files.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.ke.bella.files.configuration.BucketConfig;
import com.ke.bella.files.db.repo.FileUploadRepo;
import com.ke.bella.files.db.tables.pojos.FileDB;
import com.ke.bella.files.db.tables.pojos.FileUploadDB;
import com.ke.bella.files.protocol.OpenAIFile;
import com.ke.bella.files.protocol.UploadException;
import com.ke.bella.files.protocol.UploadOps.CreateUploadOp;
import com.ke.bella.files.protocol.UploadOps.UploadPartOp;
import com.ke.bella.files.protocol.UploadPart;
import com.ke.bella.files.service.lock.DistributedLock;
import com.ke.bella.files.service.lock.DistributedLock.LockUnavailableException;
import com.ke.bella.files.service.lock.FileUniquenessLock;
import com.ke.bella.files.service.storage.StoragePart;
import com.ke.bella.files.service.storage.StorageService;
import com.ke.bella.openapi.BellaContext;
import com.ke.bella.openapi.Operator;

public class UploadAutoCompletionTest {
    private static final String ID = "upload-1";
    private static final String SPACE = "sp-a";
    private static final String UPLOAD_LOCK_KEY = "file-api:upload:" + ID;
    private static final long MIN = UploadService.PART_SIZE_MIN;
    private static final long MAX = 4 * MIN;

    private final UploadService service = new UploadService();
    private final FileUploadRepo repo = mock(FileUploadRepo.class);
    private final StorageService storage = mock(StorageService.class);
    private final FileService files = mock(FileService.class);
    private final FileUploadDB row = new FileUploadDB();
    private final FileDB fileDB = new FileDB();
    private final OpenAIFile file = OpenAIFile.builder().id("file-1").bytes(11L).build();
    private final TreeMap<Integer, StoragePart> uploadedParts = new TreeMap<>();
    private final Object uploadLock = new Object();
    private final DistributedLock distributedLock = mock(DistributedLock.class);

    @Before
    public void setup() throws Exception {
        setOperator();
        FileUniquenessLock fileLock = mock(FileUniquenessLock.class);
        when(fileLock.executeWithLock(anyString(), anyString(), anyString(), anyLong(), any()))
                .thenAnswer(call -> ((Supplier<?>) call.getArgument(4)).get());
        when(distributedLock.execute(eq(UPLOAD_LOCK_KEY), eq(10_000L), any())).thenAnswer(call -> {
            synchronized (uploadLock) {
                return ((Supplier<?>) call.getArgument(2)).get();
            }
        });
        BucketConfig buckets = new BucketConfig();
        buckets.setPrivateBucket("bucket");
        ReflectionTestUtils.setField(service, "fileUploadRepo", repo);
        ReflectionTestUtils.setField(service, "storageService", storage);
        ReflectionTestUtils.setField(service, "fileService", files);
        ReflectionTestUtils.setField(service, "bucketConfig", buckets);
        ReflectionTestUtils.setField(service, "fileUniquenessLock", fileLock);
        ReflectionTestUtils.setField(service, "distributedLock", distributedLock);
        ReflectionTestUtils.setField(service, "maxBytes", MAX);
        ReflectionTestUtils.setField(service, "sessionTtlHours", 24L);
        row.setUploadId(ID);
        row.setSpaceCode(SPACE);
        row.setAncestorId("");
        row.setFilename("a.txt");
        row.setPurpose("assistants");
        row.setFileId("file-1");
        row.setBucket("bucket");
        row.setPath("target");
        row.setStorageUploadId("multipart");
        row.setDeclaredBytes(UploadService.UNDECLARED_BYTES);
        row.setAutoComplete(true);
        row.setStatus("PENDING");
        row.setCtime(LocalDateTime.now());
        row.setMtime(LocalDateTime.now());
        row.setExpiresAt(LocalDateTime.now().plusHours(1));
        when(repo.queryByUploadId(ID, SPACE)).thenAnswer(call -> {
            synchronized (row) {
                return new FileUploadDB(row);
            }
        });
        when(repo.recordCompletionMetadata(eq(ID), anyInt(), anyLong())).thenAnswer(call -> {
            row.setExpectedParts(call.getArgument(1));
            row.setExpectedBytes(call.getArgument(2));
            return true;
        });
        when(repo.startAutoCompletion(eq(ID), anyInt(), anyLong())).thenAnswer(call -> {
            synchronized (row) {
                assertEquals("PENDING", row.getStatus());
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
        BellaContext.setOperator(Operator.builder().userId(1L).spaceCode(SPACE).build());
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
    public void manualUploadStaysPendingAndRejectsAutomaticParameters() {
        row.setAutoComplete(false);
        assertEquals("auto_complete_disabled", assertThrows(UploadException.class, () -> last(1, 11L, 11L)).getErrorCode());
        assertEquals("auto_complete_disabled", assertThrows(UploadException.class,
                () -> service.uploadPart(ID, new UploadPartOp(1, 11L, false, null, null), stream())).getErrorCode());
        send(1, 11L);
        verify(storage, never()).listParts(anyString(), anyString(), anyString());
        assertEquals("pending", service.get(ID).getStatus());
        assertSame(file, service.complete(ID, null).getFile());
    }

    @Test
    public void validatesLastParametersBeforeWriting() {
        assertRejected(0, true, 0, 11L);
        assertRejected(1, true, null, 11L);
        assertRejected(1, true, 1, null);
        assertRejected(1, true, 2, 11L);
        assertRejected(1, true, UploadPartOp.MAX_PARTS + 1, 11L);
        assertRejected(1, true, 1, 0L);
        assertRejected(1, true, 1, MAX + 1);
        assertRejected(1, false, 1, 11L);
        row.setDeclaredBytes(12L);
        assertRejected(1, true, 1, 11L);
        verifyNoInteractions(storage);
        assertNull(row.getExpectedParts());
        assertEquals("pending", service.get(ID).getStatus());
    }

    @Test
    public void busySessionLockReturnsRetryableConflictWithoutWriting() throws Exception {
        doThrow(new LockUnavailableException()).when(distributedLock).execute(eq(UPLOAD_LOCK_KEY), eq(10_000L), any());

        UploadException error = assertThrows(UploadException.class, () -> last(1, 11L, 11L));

        assertEquals(409, error.getHttpStatus());
        assertEquals("upload_busy", error.getErrorCode());
        verifyNoInteractions(storage);
    }

    @Test
    public void automaticallyCompletesAndRejectsPartRetryAfterCompletion() {
        last(1, 11L, 11L);
        assertSame(file, service.get(ID).getFile());
        assertEquals("completed", service.get(ID).getStatus());
        assertSame(file, service.complete(ID, null).getFile());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> last(1, 11L, 11L)).getErrorCode());
        assertEquals("completion_metadata_conflict", assertThrows(UploadException.class, () -> last(1, 11L, 12L)).getErrorCode());
        verify(storage).uploadPart(eq("bucket"), eq("target"), eq("multipart"), eq(1), any(), eq(11L));
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        verify(repo).bindFileId(ID, "file-1");
        assertEquals("upload_completed", assertThrows(UploadException.class, () -> service.cancel(ID)).getErrorCode());
    }

    @Test
    public void lastFirstPersistsOnceAndLaterPartsCompleteInOrder() {
        last(3, 7L, 2 * MIN + 7L);
        last(3, 7L, 2 * MIN + 7L);
        assertEquals("completion_metadata_conflict",
                assertThrows(UploadException.class, () -> last(3, 8L, 2 * MIN + 8L)).getErrorCode());
        send(2, MIN);
        assertEquals("pending", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        send(1, MIN);
        verify(repo).recordCompletionMetadata(ID, 3, 2 * MIN + 7L);
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), argThat(parts ->
                parts.get(0).getPartNumber() == 1 && parts.get(1).getPartNumber() == 2 && parts.get(2).getPartNumber() == 3));
        assertEquals("completed", service.get(ID).getStatus());
    }

    @Test
    public void wrongPartSizesStayPendingUntilAReplacementMakesThemValid() {
        send(1, 1L);
        last(2, 7L, MIN + 7L);
        assertEquals("pending", service.get(ID).getStatus());
        send(1, MIN + 1);
        assertEquals("pending", service.get(ID).getStatus());
        send(1, MIN);
        assertEquals("completed", service.get(ID).getStatus());
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
    }

    @Test
    public void extraPartsBlockBothCompletionPathsEvenWhenBytesMatch() {
        send(1, MIN);
        send(3, 1L);
        last(2, MIN, 2 * MIN + 1L);
        assertEquals("invalid_parts", assertThrows(UploadException.class, () -> service.complete(ID, null)).getErrorCode());
        assertEquals("pending", service.get(ID).getStatus());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).bindFileId(ID, "file-1");
    }

    @Test
    public void manualCompletionCannotBypassExpectedBytesWhenBytesWereNotDeclared() {
        last(1, 101L, 100L);
        assertEquals("invalid_parts", assertThrows(UploadException.class, () -> service.complete(ID, null)).getErrorCode());
        assertEquals("pending", service.get(ID).getStatus());
        verify(storage, never()).completeMultipartUpload(anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).bindFileId(ID, "file-1");

        doThrow(new IllegalStateException("temporary listing failure"))
                .doAnswer(call -> new ArrayList<>(uploadedParts.values()))
                .when(storage).listParts("bucket", "target", "multipart");
        last(1, 100L, 100L);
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
        assertThrows(IllegalStateException.class, () -> last(1, 11L, 11L));
        assertEquals("pending", service.get(ID).getStatus());
        last(1, 11L, 11L);
        assertEquals("completed", service.get(ID).getStatus());
    }

    @Test
    public void completionFailureLeavesRecoverableCompletingSession() {
        doThrow(new IllegalStateException("transient storage failure")).doNothing().when(storage)
                .completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        last(1, 11L, 11L);
        assertEquals("completing", service.get(ID).getStatus());
        assertNull(service.get(ID).getFile());
        assertEquals("upload_state_conflict", assertThrows(UploadException.class, () -> service.cancel(ID)).getErrorCode());
        row.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        assertEquals("completed", service.complete(ID, null).getStatus());
        verify(repo).startAutoCompletion(ID, 1, 11L);
        verify(repo).bindFileId(ID, "file-1");
    }

    @Test
    public void timeoutAfterObjectIsPublishedDoesNotMergeAgain() {
        when(storage.objectExists("bucket", "target")).thenReturn(false, true);
        doThrow(new IllegalStateException("request timed out")).when(storage)
                .completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        last(1, 11L, 11L);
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
        assertEquals("upload_expired", assertThrows(UploadException.class, () -> last(1, 11L, 11L)).getErrorCode());
    }

    @Test
    public void concurrentLastPartRetriesMergeAndBindOnce() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = workers.submit(() -> concurrentLastPart(start));
            Future<String> second = workers.submit(() -> concurrentLastPart(start));
            start.countDown();
            String firstResult = first.get(5, TimeUnit.SECONDS);
            String secondResult = second.get(5, TimeUnit.SECONDS);
            assertEquals("ok", firstResult.equals("ok") ? firstResult : secondResult);
            assertEquals("upload_state_conflict", firstResult.equals("ok") ? secondResult : firstResult);
        } finally {
            workers.shutdownNow();
        }
        verify(storage).completeMultipartUpload(eq("bucket"), eq("target"), eq("multipart"), anyList());
        verify(repo).bindFileId(ID, "file-1");
    }

    private String concurrentLastPart(CountDownLatch start) throws InterruptedException {
        setOperator();
        try {
            start.await();
            last(1, 11L, 11L);
            return "ok";
        } catch (UploadException exception) {
            return exception.getErrorCode();
        } finally {
            BellaContext.clearAll();
        }
    }

    private UploadPart last(int number, long size, long bytes) {
        return service.uploadPart(ID, new UploadPartOp(number, size, true, number, bytes), stream());
    }

    private UploadPart send(int number, long size) {
        return service.uploadPart(ID, new UploadPartOp(number, size, null, null, null), stream());
    }

    private void assertRejected(int number, boolean last, Integer parts, Long bytes) {
        assertEquals(400, assertThrows(UploadException.class,
                () -> service.uploadPart(ID, new UploadPartOp(number, 11L, last, parts, bytes), stream())).getHttpStatus());
    }

    private ByteArrayInputStream stream() {
        return new ByteArrayInputStream(new byte[0]);
    }
}
