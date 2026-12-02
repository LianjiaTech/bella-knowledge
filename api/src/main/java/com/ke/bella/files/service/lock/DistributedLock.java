package com.ke.bella.files.service.lock;

import java.util.function.Supplier;

public interface DistributedLock {
    boolean tryLockWithLease(String key, long leaseMs) throws InterruptedException;

    void unlock(String key);

    <T> T execute(String key, long waitMs, Supplier<T> action) throws InterruptedException, LockUnavailableException;

    <T> T executeWithLease(String key, long leaseMs, Supplier<T> action) throws InterruptedException, LockUnavailableException;

    <T> T executeReadWrite(String key, boolean exclusive, long waitMs, Supplier<T> action)
            throws InterruptedException, LockUnavailableException;

    class LockUnavailableException extends Exception {
    }
}
