package com.ke.bella.files.service.lock;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import com.ke.bella.files.service.lock.DistributedLock.LockUnavailableException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisFileUniquenessLock implements FileUniquenessLock {

    private static final String LOCK_PREFIX = "file-api:file:uniqueness:";
    private static final String MOVE_LOCK_PREFIX = "file-api:file:move:";

    private final DistributedLock distributedLock;

    @Override
    public boolean tryLock(String spaceCode, String ancestorId, String filename, long timeoutMs) {
        String key = buildLockKey(spaceCode, ancestorId, filename);
        try {
            return distributedLock.tryLockWithLease(key, timeoutMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            LOGGER.error("Interrupted while acquiring file uniqueness lock: {}", key, exception);
            return false;
        } catch (RuntimeException exception) {
            LOGGER.error("Error acquiring file uniqueness lock: {}", key, exception);
            return false;
        }
    }

    @Override
    public void unlock(String spaceCode, String ancestorId, String filename) {
        String key = buildLockKey(spaceCode, ancestorId, filename);
        try {
            distributedLock.unlock(key);
        } catch (RuntimeException exception) {
            LOGGER.error("Error releasing file uniqueness lock: {}", key, exception);
        }
    }

    @Override
    public <T> T executeWithLock(String spaceCode, String ancestorId, String filename,
            long timeoutMs, Supplier<T> action) {
        String key = buildLockKey(spaceCode, ancestorId, filename);
        try {
            return distributedLock.executeWithLease(key, timeoutMs, action);
        } catch (LockUnavailableException exception) {
            LOGGER.warn("File operation conflict detected for file uniqueness lock: {}", key);
            throw new IllegalStateException(String.format("File '%s' is being operated by another user, please try again later", filename));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Lock acquisition interrupted", exception);
        }
    }

    @Override
    public <T> T executeWithMoveLock(String spaceCode, boolean directory,
            long timeoutMs, Supplier<T> action) {
        String key = MOVE_LOCK_PREFIX + spaceCode;
        try {
            return distributedLock.executeReadWrite(key, directory, timeoutMs, action);
        } catch (LockUnavailableException exception) {
            LOGGER.warn("File move conflict detected for space lock: {}", key);
            throw new IllegalStateException(String.format("Space '%s' has another file move in progress, please try again later", spaceCode));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Move lock acquisition interrupted", exception);
        }
    }

    private String buildLockKey(String spaceCode, String ancestorId, String filename) {
        try {
            String normalizedAncestorId = StringUtils.trimToNull(ancestorId);
            String encodedFilename = URLEncoder.encode(filename, StandardCharsets.UTF_8.name());
            return LOCK_PREFIX + spaceCode + ":" + normalizedAncestorId + ":" + encodedFilename;
        } catch (UnsupportedEncodingException exception) {
            throw new IllegalStateException("Failed to build lock key", exception);
        }
    }
}
