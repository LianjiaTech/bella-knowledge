package com.ke.bella.files.service.lock;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.Before;
import org.junit.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import com.ke.bella.files.service.lock.DistributedLock.LockUnavailableException;

public class RedisDistributedLockTest {
    private static final String KEY = "test:resource";
    private static final long WAIT_MS = 10000L;
    private final RedissonClient redissonClient = mock(RedissonClient.class);
    private final RLock lock = mock(RLock.class);
    private final DistributedLock distributedLock = new RedisDistributedLock(redissonClient);

    @Before
    public void setup() {
        when(redissonClient.getLock(KEY)).thenReturn(lock);
    }

    @Test
    public void busyLockDoesNotRunActionOrUnlock() throws Exception {
        when(lock.tryLock(WAIT_MS, TimeUnit.MILLISECONDS)).thenReturn(false);
        Supplier<?> action = mock(Supplier.class);

        assertThrows(LockUnavailableException.class, () -> distributedLock.execute(KEY, WAIT_MS, action));

        verifyNoInteractions(action);
        verify(lock, never()).unlock();
    }

    @Test
    public void actionFailurePropagatesAndReleasesLock() throws Exception {
        when(lock.tryLock(WAIT_MS, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        IllegalStateException failure = new IllegalStateException("action failed");

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> distributedLock.execute(KEY, WAIT_MS, () -> {
            throw failure;
        }));

        assertSame(failure, error);
        verify(lock).unlock();
    }
}
