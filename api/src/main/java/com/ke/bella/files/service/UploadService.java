package com.ke.bella.files.service;

import static com.ke.bella.files.db.IDGenerator.FILE_ID_GENERATOR;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import com.ke.bella.files.configuration.BucketConfig;
import com.ke.bella.files.db.IDGenerator;
import com.ke.bella.files.db.repo.FileUploadRepo;
import com.ke.bella.files.db.tables.pojos.FileDB;
import com.ke.bella.files.db.tables.pojos.FileUploadDB;
import com.ke.bella.files.enums.FilePurpose;
import com.ke.bella.files.enums.FileType;
import com.ke.bella.files.enums.NodeType;
import com.ke.bella.files.protocol.OpenAIFile;
import com.ke.bella.files.protocol.Upload;
import com.ke.bella.files.protocol.UploadException;
import com.ke.bella.files.protocol.UploadOps.CompleteUploadOp;
import com.ke.bella.files.protocol.UploadOps.CreateUploadOp;
import com.ke.bella.files.protocol.UploadPart;
import com.ke.bella.files.service.lock.DistributedLock;
import com.ke.bella.files.service.lock.DistributedLock.LockUnavailableException;
import com.ke.bella.files.service.lock.FileUniquenessLock;
import com.ke.bella.files.service.storage.StoragePart;
import com.ke.bella.files.service.storage.StorageService;
import com.ke.bella.files.utils.BellaContextHelper;
import com.ke.bella.files.utils.FilePurposeClassifier;
import com.ke.bella.files.utils.JsonUtils;
import com.ke.bella.files.utils.FileUtils;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class UploadService {
    public static final long PART_SIZE_MIN = 5L * 1024 * 1024;
    public static final long PART_SIZE_MAX = 5L * 1024 * 1024 * 1024;
    public static final int MAX_PARTS = 10000;
    // declared_bytes 列非空，未声明大小的会话用 -1 占位
    public static final long UNDECLARED_BYTES = -1L;
    private static final long FILE_LOCK_TIMEOUT_MS = 10000L;
    private static final long UPLOAD_LOCK_WAIT_MS = 10000L;
    private static final String UPLOAD_LOCK_PREFIX = "file-api:upload:";
    private static final IDGenerator UPLOAD_ID_GENERATOR = new IDGenerator("upload-");

    @Autowired
    private FileUploadRepo fileUploadRepo;
    @Autowired
    private FileService fileService;
    @Autowired
    private StorageService storageService;
    @Autowired
    private BucketConfig bucketConfig;
    @Autowired
    private FileUniquenessLock fileUniquenessLock;
    @Autowired
    private DistributedLock distributedLock;
    @Value("${bella.file-api.upload.max-bytes:5368709120}")
    private long maxBytes;
    @Value("${bella.file-api.upload.session-ttl-hours:720}")
    private long sessionTtlHours;

    public Upload create(CreateUploadOp op) {
        Assert.notNull(op, "request body is required");
        Assert.hasText(op.getFilename(), "filename is required");
        if(op.getBytes() != null) {
            Assert.isTrue(op.getBytes() > 0, "bytes must be greater than 0");
            Assert.isTrue(op.getBytes() <= maxBytes, "bytes exceeds the maximum of " + maxBytes);
        }
        Assert.isTrue(StringUtils.length(op.getDescription()) <= 256, "description cannot exceed 256 characters");
        validateJsonLength(op.getCities(), 512, "cities");
        validateJsonLength(op.getTags(), 512, "tags");

        String spaceCode = StringUtils.defaultIfBlank(op.getSpaceCode(), BellaContextHelper.getOperateSpaceCode());
        String purpose = op.getPurpose();
        if(!FilePurposeClassifier.allowedPurposes().contains(purpose)) {
            LOGGER.info("Invalid purpose '{}', force to '{}'", purpose, FilePurpose.TEMP.getValue());
            purpose = FilePurpose.TEMP.getValue();
        }
        validateAncestorDirectory(spaceCode, op.getAncestorId());
        if(fileService.exists(spaceCode, op.getAncestorId(), op.getFilename())) {
            throw new UploadException(409, "file_already_exists", "file already exists: " + op.getFilename());
        }

        FileType fileType = FilePurposeClassifier.classify(purpose);
        String fileId = FILE_ID_GENERATOR.generateWithType(fileType, spaceCode);
        String extension = StringUtils.defaultString(FileUtils.getFileExtension(op.getFilename()));
        String bucket = FilePurpose.VISION.getValue().equals(purpose) ? bucketConfig.getPublicBucket() : bucketConfig.getPrivateBucket();
        String path = purpose + "/" + fileId + (StringUtils.isEmpty(extension) ? "" : "." + extension);
        String mimeType = StringUtils.defaultString(op.getMimeType());
        String type = StringUtils.isEmpty(mimeType) ? "" : StringUtils.substringBefore(mimeType, "/");
        String storageUploadId = storageService.createMultipartUpload(bucket, path, mimeType, op.getFilename(), "");

        FileUploadDB row = new FileUploadDB();
        row.setUploadId(UPLOAD_ID_GENERATOR.generateWithSpaceCode(spaceCode));
        row.setSpaceCode(spaceCode);
        row.setAkCode(StringUtils.defaultString(BellaContextHelper.getOperatorAkCode()));
        row.setFileId(fileId);
        row.setFilename(op.getFilename());
        row.setExtension(extension);
        row.setPurpose(purpose);
        row.setMimeType(mimeType);
        row.setType(type);
        row.setCharset("");
        row.setBucket(bucket);
        row.setPath(path);
        row.setDeclaredBytes(op.getBytes() == null ? UNDECLARED_BYTES : op.getBytes());
        row.setStorageUploadId(storageUploadId);
        row.setAutoComplete(op.isAutoComplete());
        row.setAncestorId(StringUtils.defaultString(op.getAncestorId()));
        row.setMetadata(op.getMetadata());
        row.setDescription(StringUtils.defaultString(op.getDescription()));
        row.setCities(op.getCities() == null ? "" : JsonUtils.toJson(op.getCities()));
        row.setTags(op.getTags() == null ? "" : JsonUtils.toJson(op.getTags()));
        row.setStatus("PENDING");
        row.setExpiresAt(LocalDateTime.now().plusHours(sessionTtlHours));
        try {
            return toUpload(fileUploadRepo.insert(row), null);
        } catch (Exception e) {
            try {
                storageService.abortMultipartUpload(bucket, path, storageUploadId);
            } catch (Exception abortError) {
                LOGGER.warn("Failed to abort multipart upload after session insert failure", abortError);
            }
            throw e;
        }
    }

    public UploadPart uploadPart(String uploadId, int partNumber, InputStream inputStream, long contentLength) {
        return uploadPart(uploadId, partNumber, inputStream, contentLength, null, null, null);
    }

    public UploadPart uploadPart(String uploadId, int partNumber, InputStream inputStream, long contentLength,
            Boolean isLast, Integer totalParts, Long totalBytes) {
        FileUploadDB session = loadSession(uploadId);
        validatePartRequest(session, partNumber, contentLength, isLast, totalParts, totalBytes);
        if(!Boolean.TRUE.equals(session.getAutoComplete())) {
            requirePending(session);
            return storePart(session, partNumber, inputStream, contentLength);
        }
        return withUploadLock(uploadId, () -> {
            FileUploadDB current = loadSession(uploadId);
            boolean last = Boolean.TRUE.equals(isLast);
            if(last) {
                requireMatchingMetadata(current, totalParts, totalBytes);
            }
            requirePending(current);
            UploadPart part = storePart(current, partNumber, inputStream, contentLength);
            if(last) {
                current = recordCompletionMetadata(current, totalParts, totalBytes);
            }
            if(current.getExpectedParts() != null) {
                try {
                    tryAutoComplete(current);
                } catch (RuntimeException exception) {
                    LOGGER.warn("Automatic completion failed for {}; retry via /complete", uploadId, exception);
                }
            }
            return part;
        });
    }

    private void validatePartRequest(FileUploadDB session, int partNumber, long contentLength,
            Boolean isLast, Integer totalParts, Long totalBytes) {
        if(partNumber < 1 || partNumber > MAX_PARTS) {
            throw badRequest("invalid_part_number", "part_number must be between 1 and " + MAX_PARTS);
        }
        if(contentLength <= 0 || contentLength > PART_SIZE_MAX) {
            throw badRequest("invalid_part_size", "part size must be between 1 and " + PART_SIZE_MAX);
        }
        if(!Boolean.TRUE.equals(session.getAutoComplete()) && (isLast != null || totalParts != null || totalBytes != null)) {
            throw badRequest("auto_complete_disabled", "automatic completion parameters require auto_complete");
        }
        if(!Boolean.TRUE.equals(isLast)) {
            if(totalParts != null || totalBytes != null) {
                throw badRequest("invalid_completion_metadata", "total_parts and total_bytes require is_last=true");
            }
            return;
        }
        if(totalParts == null || totalParts < 1 || totalParts > MAX_PARTS || partNumber != totalParts) {
            throw badRequest("invalid_completion_metadata", "total_parts must equal part_number and be between 1 and " + MAX_PARTS);
        }
        if(totalBytes == null || totalBytes <= 0 || totalBytes > maxBytes) {
            throw badRequest("invalid_completion_metadata", "total_bytes must be between 1 and " + maxBytes);
        }
        if(isDeclared(session) && !Objects.equals(totalBytes, session.getDeclaredBytes())) {
            throw badRequest("invalid_completion_metadata", "total_bytes must match the bytes declared when creating the upload");
        }
    }

    private void requireMatchingMetadata(FileUploadDB session, int parts, long bytes) {
        if(session.getExpectedParts() != null
                && (!Objects.equals(session.getExpectedParts(), parts) || !Objects.equals(session.getExpectedBytes(), bytes))) {
            throw conflict("completion_metadata_conflict", "total_parts and total_bytes differ from the previously submitted values");
        }
    }

    private FileUploadDB recordCompletionMetadata(FileUploadDB session, int parts, long bytes) {
        if(session.getExpectedParts() != null) {
            return session;
        }
        String uploadId = session.getUploadId();
        if(fileUploadRepo.recordCompletionMetadata(uploadId, parts, bytes)) {
            session.setExpectedParts(parts);
            session.setExpectedBytes(bytes);
            return session;
        }
        FileUploadDB current = loadSession(uploadId);
        requirePending(current);
        requireMatchingMetadata(current, parts, bytes);
        if(current.getExpectedParts() == null) {
            throw conflict("upload_state_conflict", "completion metadata could not be saved; retry the last part");
        }
        return current;
    }

    private UploadPart storePart(FileUploadDB session, int partNumber, InputStream inputStream, long contentLength) {
        String etag = storageService.uploadPart(session.getBucket(), session.getPath(), session.getStorageUploadId(), partNumber,
                inputStream, contentLength);
        return toUploadPart(session.getUploadId(), partNumber, contentLength, etag, LocalDateTime.now());
    }

    private UploadPart toUploadPart(String uploadId, int partNumber, long size, String etag, LocalDateTime timestamp) {
        String normalized = normalizeEtag(etag);
        return UploadPart.builder().id(partId(partNumber, normalized)).uploadId(uploadId).createdAt(epochSeconds(timestamp))
                .partNumber(partNumber).size(size).etag(normalized).build();
    }

    private void tryAutoComplete(FileUploadDB session) {
        List<StoragePart> parts;
        List<StoragePart> uploadedParts = listStorageParts(session);
        try {
            parts = validateParts(session, uploadedParts, null);
        } catch (UploadException invalidParts) {
            return;
        }
        withFileLock(session, () -> completeLocked(loadSession(session.getUploadId()), null, parts));
    }

    public Upload get(String uploadId) {
        FileUploadDB session = findSession(uploadId);
        OpenAIFile file = "COMPLETED".equals(session.getStatus()) ? fileService.getFile(session.getFileId()) : null;
        Upload upload = toUpload(session, file);
        if(isExpired(session)) {
            upload.setStatus("expired");
        }
        return upload;
    }

    public Upload complete(String uploadId, CompleteUploadOp op) {
        FileUploadDB session = loadSession(uploadId);
        if("COMPLETED".equals(session.getStatus())) {
            return toUpload(session, fileService.getFile(session.getFileId()));
        }
        Supplier<Upload> complete = () ->
                withFileLock(session, () -> completeLocked(loadSession(uploadId), op, null));
        return Boolean.TRUE.equals(session.getAutoComplete()) ? withUploadLock(uploadId, complete) : complete.get();
    }

    private <T> T withUploadLock(String uploadId, Supplier<T> action) {
        try {
            return distributedLock.execute(UPLOAD_LOCK_PREFIX + uploadId, UPLOAD_LOCK_WAIT_MS, action);
        } catch (LockUnavailableException exception) {
            throw conflict("upload_busy", "another operation is in progress; retry the request");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw conflict("upload_busy", "waiting for the upload was interrupted; retry the request");
        }
    }

    private Upload withFileLock(FileUploadDB session, Supplier<Upload> action) {
        return fileUniquenessLock.executeWithLock(session.getSpaceCode(), session.getAncestorId(), session.getFilename(),
                FILE_LOCK_TIMEOUT_MS, action);
    }

    private Upload completeLocked(FileUploadDB current, CompleteUploadOp op, List<StoragePart> autoParts) {
        String uploadId = current.getUploadId();
        if("COMPLETED".equals(current.getStatus())) {
            return toUpload(current, fileService.getFile(current.getFileId()));
        }
        if(!"PENDING".equals(current.getStatus()) && !"COMPLETING".equals(current.getStatus())) {
            throw conflict("upload_state_conflict", "upload cannot be completed in state " + current.getStatus());
        }
        FileDB existingById = getFileIfPresent(current.getFileId());
        if(existingById != null) {
            if(current.getExpectedBytes() != null) {
                if(!current.getExpectedBytes().equals(existingById.getBytes())) {
                    throw conflict("invalid_completed_size", "existing file size does not match total_bytes");
                }
                completedObjectBytes(current);
            }
            return finalizeFileUpload(current, existingById);
        }
        if(fileService.exists(current.getSpaceCode(), current.getAncestorId(), current.getFilename())) {
            throw conflict("file_already_exists", "file already exists: " + current.getFilename());
        }
        boolean objectExists = storageService.objectExists(current.getBucket(), current.getPath());
        List<StoragePart> parts = objectExists ? null : (autoParts != null ? autoParts : validateParts(current, listStorageParts(current), op));
        Long finalBytes = objectExists ? completedObjectBytes(current) : null;
        if("PENDING".equals(current.getStatus())) {
            boolean started;
            if(autoParts != null) {
                started = fileUploadRepo.startAutoCompletion(uploadId, current.getExpectedParts(), current.getExpectedBytes());
            } else {
                started = fileUploadRepo.casStatus(uploadId, "PENDING", "COMPLETING");
            }
            if(!started) {
                throw conflict("upload_completing", "upload state changed while completing");
            }
        }
        if(!objectExists) {
            completeStorageUpload(current, parts);
            finalBytes = completedObjectBytes(current);
        }
        FileService.FileUploadContext fileContext = fileService.createFileWithId(current.getSpaceCode(), current.getFileId(), current.getBucket(),
                current.getPath(), current.getFilename(), finalBytes, current.getPurpose(), current.getMetadata(), current.getMimeType(),
                current.getType(), current.getExtension(), emptyToNull(current.getAncestorId()), current.getDescription(),
                jsonList(current.getCities()), jsonList(current.getTags()));
        return finalizeFileUpload(current, fileContext.getFileDB());
    }

    private long completedObjectBytes(FileUploadDB session) {
        Long expectedBytes = session.getExpectedBytes();
        if(expectedBytes == null && isDeclared(session)) {
            return session.getDeclaredBytes();
        }
        long actualBytes = storageService.objectSize(session.getBucket(), session.getPath());
        if(expectedBytes != null && actualBytes != expectedBytes) {
            throw conflict("invalid_completed_size", "completed object size does not match total_bytes");
        }
        return actualBytes;
    }

    private List<StoragePart> listStorageParts(FileUploadDB session) {
        return storageService.listParts(session.getBucket(), session.getPath(), session.getStorageUploadId());
    }

    private void completeStorageUpload(FileUploadDB session, List<StoragePart> parts) {
        try {
            storageService.completeMultipartUpload(session.getBucket(), session.getPath(), session.getStorageUploadId(), parts);
        } catch (RuntimeException exception) {
            if(!storageService.objectExists(session.getBucket(), session.getPath())) {
                throw exception;
            }
            LOGGER.warn("Multipart completion returned an error but target object exists, continuing upload recovery: {}",
                    session.getUploadId(), exception);
        }
    }

    private Upload finalizeFileUpload(FileUploadDB session, FileDB fileDB) {
        OpenAIFile file = fileService.finalizeFileUpload(fileDB, session.getMetadata());
        fileUploadRepo.bindFileId(session.getUploadId(), session.getFileId());
        session.setStatus("COMPLETED");
        return toUpload(session, file);
    }

    public Upload cancel(String uploadId) {
        FileUploadDB session = loadSession(uploadId);
        if(Boolean.TRUE.equals(session.getAutoComplete())) {
            return withUploadLock(uploadId, () -> cancelPending(loadSession(uploadId)));
        }
        return cancelPending(session);
    }

    private Upload cancelPending(FileUploadDB session) {
        String uploadId = session.getUploadId();
        if("CANCELLED".equals(session.getStatus())) {
            return toUpload(session, null);
        }
        if("COMPLETED".equals(session.getStatus())) {
            throw badRequest("upload_completed", "completed upload cannot be cancelled");
        }
        if(!fileUploadRepo.casStatus(uploadId, "PENDING", "CANCELLED")) {
            throw conflict("upload_state_conflict", "upload cannot be cancelled in state " + session.getStatus());
        }
        try {
            storageService.abortMultipartUpload(session.getBucket(), session.getPath(), session.getStorageUploadId());
        } catch (Exception e) {
            LOGGER.warn("Failed to abort multipart upload {}, lifecycle rule will clean it up", uploadId, e);
        }
        session.setStatus("CANCELLED");
        return toUpload(session, null);
    }

    public List<UploadPart> listParts(String uploadId) {
        FileUploadDB session = loadSession(uploadId);
        requirePending(session);
        return storageService.listParts(session.getBucket(), session.getPath(), session.getStorageUploadId()).stream()
                .map(part -> {
                    String etag = normalizeEtag(part.getEtag());
                    return UploadPart.builder().id(partId(part.getPartNumber(), etag)).uploadId(uploadId)
                            .partNumber(part.getPartNumber()).size(part.getSize()).etag(etag).build();
                })
                .collect(Collectors.toList());
    }

    private List<StoragePart> validateParts(FileUploadDB session, List<StoragePart> parts, CompleteUploadOp op) {
        List<StoragePart> sorted = new ArrayList<>(parts == null ? Collections.emptyList() : parts);
        Integer expectedParts = session.getExpectedParts();
        if(expectedParts != null && sorted.size() != expectedParts) {
            throw badRequest("invalid_parts", "uploaded part count " + sorted.size() + " does not match total_parts " + expectedParts);
        }
        sorted.sort(Comparator.comparingInt(StoragePart::getPartNumber));
        long total = 0;
        for (int index = 0; index < sorted.size(); index++) {
            StoragePart part = sorted.get(index);
            int expected = index + 1;
            if(part.getPartNumber() != expected) {
                throw badRequest("invalid_parts", "missing or unexpected part_number " + expected);
            }
            // 非末位分片小于 S3 下限时必须在 CAS 之前拒绝：进入 COMPLETING 后分片无法重传，会话会永久卡死
            if(index < sorted.size() - 1 && part.getSize() < PART_SIZE_MIN) {
                throw badRequest("invalid_parts",
                        "part " + part.getPartNumber() + " size " + part.getSize() + " is below the minimum of " + PART_SIZE_MIN);
            }
            if(expectedParts != null && StringUtils.isEmpty(normalizeEtag(part.getEtag()))) {
                throw badRequest("invalid_parts", "missing ETag for part_number " + expected);
            }
            total += part.getSize();
        }
        Long expectedBytes = session.getExpectedBytes();
        if(expectedBytes != null && total != expectedBytes) {
            throw badRequest("invalid_parts", "uploaded bytes " + total + " does not match total_bytes " + expectedBytes);
        }
        if(isDeclared(session)) {
            if(total != session.getDeclaredBytes()) {
                throw badRequest("invalid_parts", "uploaded bytes " + total + " does not match declared bytes " + session.getDeclaredBytes());
            }
        } else if(total > maxBytes) {
            // 未声明大小时，总量上限只能在 complete 时校验，且必须在 CAS 之前拒绝
            throw badRequest("invalid_parts", "uploaded bytes " + total + " exceeds the maximum of " + maxBytes);
        }
        if(op != null && op.getPartIds() != null) {
            Map<Integer, String> expected = new HashMap<>();
            op.getPartIds().forEach(id -> {
                ParsedPartId parsed = parsePartId(id);
                expected.put(parsed.partNumber, parsed.etag);
            });
            for (StoragePart part : sorted) {
                String etag = expected.get(part.getPartNumber());
                if(etag == null || !normalizeEtag(part.getEtag()).equals(etag)) {
                    throw badRequest("invalid_parts", "part_id mismatch for part_number " + part.getPartNumber());
                }
            }
            if(expected.size() != sorted.size()) {
                throw badRequest("invalid_parts", "part_ids count does not match uploaded parts");
            }
        }
        return sorted;
    }

    private FileUploadDB loadSession(String uploadId) {
        FileUploadDB session = findSession(uploadId);
        if(isExpired(session)) {
            throw badRequest("upload_expired", "upload has expired: " + uploadId);
        }
        return session;
    }

    private FileUploadDB findSession(String uploadId) {
        FileUploadDB session = fileUploadRepo.queryByUploadId(uploadId, BellaContextHelper.getOperateSpaceCode());
        if(session == null) {
            throw new UploadException(404, "upload_not_found", "upload not found: " + uploadId);
        }
        return session;
    }

    private boolean isExpired(FileUploadDB session) {
        return "PENDING".equals(session.getStatus()) && session.getExpiresAt().isBefore(LocalDateTime.now());
    }

    private boolean isDeclared(FileUploadDB session) {
        return session.getDeclaredBytes() != null && session.getDeclaredBytes() >= 0;
    }

    private void requirePending(FileUploadDB session) {
        if(!"PENDING".equals(session.getStatus())) {
            throw conflict("upload_state_conflict", "upload is in state " + session.getStatus());
        }
    }

    private void validateAncestorDirectory(String spaceCode, String ancestorId) {
        if(StringUtils.isEmpty(ancestorId)) {
            return;
        }
        FileDB ancestor = fileService.getFile0(ancestorId);
        if(ancestor == null) {
            throw new UploadException(404, "ancestor_not_found", "ancestor not found: " + ancestorId);
        }
        Assert.isTrue(NodeType.from(ancestor) == NodeType.DIRECTORY, "ancestor_id must refer to a directory");
        Assert.isTrue(StringUtils.equals(spaceCode, ancestor.getSpaceCode()), "space_code mismatch between context and ancestor_id");
    }

    private Upload toUpload(FileUploadDB session, OpenAIFile file) {
        Long bytes = isDeclared(session) ? session.getDeclaredBytes() : (file == null ? null : file.getBytes());
        return Upload.builder().id(session.getUploadId()).filename(session.getFilename()).purpose(session.getPurpose())
                .bytes(bytes).status(session.getStatus().toLowerCase(Locale.ROOT))
                .createdAt(epochSeconds(session.getCtime())).expiresAt(epochSeconds(session.getExpiresAt())).file(file)
                .partSizeMin(PART_SIZE_MIN).partSizeMax(PART_SIZE_MAX).maxParts(MAX_PARTS).build();
    }

    private long epochSeconds(LocalDateTime value) {
        return value.atZone(ZoneId.systemDefault()).toEpochSecond();
    }

    private void validateJsonLength(List<String> values, int maxLength, String field) {
        if(values != null) {
            Assert.isTrue(JsonUtils.toJson(values).length() <= maxLength, field + " JSON cannot exceed " + maxLength + " characters");
        }
    }

    private String partId(int partNumber, String etag) {
        return "part_" + partNumber + "_" + etag;
    }

    private ParsedPartId parsePartId(String id) {
        if(StringUtils.isEmpty(id) || !id.startsWith("part_")) {
            throw badRequest("invalid_parts", "invalid part_id: " + id);
        }
        int separator = id.indexOf('_', 5);
        try {
            return new ParsedPartId(Integer.parseInt(id.substring(5, separator)), id.substring(separator + 1));
        } catch (Exception e) {
            throw badRequest("invalid_parts", "invalid part_id: " + id);
        }
    }

    private String normalizeEtag(String etag) {
        return StringUtils.remove(StringUtils.defaultString(etag), '"');
    }

    private String emptyToNull(String value) {
        return StringUtils.isEmpty(value) ? null : value;
    }

    private FileDB getFileIfPresent(String fileId) {
        try {
            return fileService.getFile0(fileId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> jsonList(String value) {
        return StringUtils.isEmpty(value) ? null : JsonUtils.fromJson(value, List.class);
    }

    private UploadException badRequest(String code, String message) {
        return new UploadException(400, code, message);
    }

    private UploadException conflict(String code, String message) {
        return new UploadException(409, code, message);
    }

    private static class ParsedPartId {
        private final int partNumber;
        private final String etag;

        private ParsedPartId(int partNumber, String etag) {
            this.partNumber = partNumber;
            this.etag = etag;
        }
    }
}
