package com.ke.bella.files.service.lock;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import com.ke.bella.files.protocol.UploadException;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class UploadSessionLock {
    private final RedissonClient redissonClient;

    public <T> T execute(String uploadId, Supplier<T> action) {
        RLock lock = redissonClient.getLock("file-api:upload:" + uploadId);
        try {
            if(!lock.tryLock(10, TimeUnit.SECONDS)) {
                throw new UploadException(409, "upload_busy", "another operation is in progress; retry the request");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new UploadException(409, "upload_busy", "waiting for the upload was interrupted; retry the request");
        }
        try {
            return action.get();
        } finally {
            if(lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
