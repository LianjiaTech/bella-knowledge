package com.ke.bella.files.service.lock;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.redisson.api.RLock;
import org.redisson.api.RReadWriteLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class RedisDistributedLock implements DistributedLock {
    private final RedissonClient redissonClient;

    @Override
    public boolean tryLockWithLease(String key, long leaseMs) throws InterruptedException {
        return redissonClient.getLock(key).tryLock(0, leaseMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void unlock(String key) {
        unlockIfHeld(redissonClient.getLock(key));
    }

    @Override
    public <T> T execute(String key, long waitMs, Supplier<T> action) throws InterruptedException, LockUnavailableException {
        return execute(redissonClient.getLock(key), waitMs, null, action);
    }

    @Override
    public <T> T executeWithLease(String key, long leaseMs, Supplier<T> action) throws InterruptedException, LockUnavailableException {
        return execute(redissonClient.getLock(key), 0, leaseMs, action);
    }

    @Override
    public <T> T executeReadWrite(String key, boolean exclusive, long waitMs, Supplier<T> action)
            throws InterruptedException, LockUnavailableException {
        RReadWriteLock readWriteLock = redissonClient.getReadWriteLock(key);
        return execute(exclusive ? readWriteLock.writeLock() : readWriteLock.readLock(), waitMs, null, action);
    }

    private <T> T execute(RLock lock, long waitMs, Long leaseMs, Supplier<T> action)
            throws InterruptedException, LockUnavailableException {
        boolean acquired = leaseMs == null ? lock.tryLock(waitMs, TimeUnit.MILLISECONDS)
                : lock.tryLock(waitMs, leaseMs, TimeUnit.MILLISECONDS);
        if(!acquired) {
            throw new LockUnavailableException();
        }
        try {
            return action.get();
        } finally {
            unlockIfHeld(lock);
        }
    }

    private void unlockIfHeld(RLock lock) {
        if(lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }
}
