package com.ke.bella.files.service.lock;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.redisson.api.RLock;
import org.redisson.api.RReadWriteLock;
import org.redisson.api.RedissonClient;

import com.ke.bella.files.protocol.UploadException;

@RunWith(MockitoJUnitRunner.class)
public class RedisFileUniquenessLockTest {
    private static final long TIMEOUT_MS = 30000L;

    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RReadWriteLock readWriteLock;
    @Mock
    private RLock readLock;
    @Mock
    private RLock writeLock;
    @Mock
    private RLock uniquenessLock;
    @InjectMocks
    private RedisFileUniquenessLock fileLock;

    @Before
    public void setup() {
        when(redissonClient.getReadWriteLock("file-api:file:move:sp-a")).thenReturn(readWriteLock);
        when(readWriteLock.readLock()).thenReturn(readLock);
        when(readWriteLock.writeLock()).thenReturn(writeLock);
    }

    @Test
    public void directoryMoveUsesSpaceWriteLock() throws Exception {
        when(writeLock.tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(writeLock.isHeldByCurrentThread()).thenReturn(true);

        String result = fileLock.executeWithMoveLock("sp-a", true, TIMEOUT_MS, () -> "moved");

        assertEquals("moved", result);
        verify(writeLock).tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        verify(writeLock).unlock();
        verify(readLock, never()).tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    @Test
    public void fileMoveUsesSpaceReadLock() throws Exception {
        when(readLock.tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(readLock.isHeldByCurrentThread()).thenReturn(true);

        String result = fileLock.executeWithMoveLock("sp-a", false, TIMEOUT_MS, () -> "moved");

        assertEquals("moved", result);
        verify(readLock).tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        verify(readLock).unlock();
        verify(writeLock, never()).tryLock(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    @Test
    public void rootAncestorVariantsUseSameUniquenessLockKey() throws Exception {
        String key = "file-api:file:uniqueness:sp-a:null:name.txt";
        when(redissonClient.getLock(key)).thenReturn(uniquenessLock);
        when(uniquenessLock.tryLock(0, TIMEOUT_MS, TimeUnit.MILLISECONDS)).thenReturn(true);

        fileLock.tryLock("sp-a", null, "name.txt", TIMEOUT_MS);
        fileLock.tryLock("sp-a", "", "name.txt", TIMEOUT_MS);
        fileLock.tryLock("sp-a", "  ", "name.txt", TIMEOUT_MS);

        verify(redissonClient, times(3)).getLock(key);
        verify(uniquenessLock, times(3)).tryLock(0, TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    @Test
    public void uploadLockTimeoutReportsBusyWithoutFailingTheUpload() throws Exception {
        when(redissonClient.getReadWriteLock("file-api:file:upload:upload-1")).thenReturn(readWriteLock);
        when(writeLock.tryLock(10, TimeUnit.SECONDS)).thenReturn(false);

        UploadException error = assertThrows(UploadException.class,
                () -> fileLock.executeWithUploadLock("upload-1", true, () -> "never"));

        assertEquals("upload_busy", error.getErrorCode());
        assertEquals(409, error.getHttpStatus());
        verify(writeLock, never()).unlock();
    }

    @Test
    public void uploadPartUsesReadLockAndCompletionUsesWriteLock() throws Exception {
        when(redissonClient.getReadWriteLock("file-api:file:upload:upload-1")).thenReturn(readWriteLock);
        when(readLock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        when(writeLock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);

        assertEquals("part", fileLock.executeWithUploadLock("upload-1", false, () -> "part"));
        assertEquals("complete", fileLock.executeWithUploadLock("upload-1", true, () -> "complete"));

        verify(readLock).unlock();
        verify(writeLock).unlock();
    }
}
