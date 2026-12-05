package com.ke.bella.files.service.lock;

import java.util.function.Supplier;

public interface FileUniquenessLock {

    boolean tryLock(String spaceCode, String ancestorId, String filename, long timeoutMs);

    void unlock(String spaceCode, String ancestorId, String filename);

    <T> T executeWithLock(String spaceCode, String ancestorId, String filename,
            long timeoutMs, Supplier<T> action);

    <T> T executeWithUploadLock(String uploadId, boolean exclusive, Supplier<T> action);

    <T> T executeWithMoveLock(String spaceCode, boolean directory,
            long timeoutMs, Supplier<T> action);
}
