package com.ke.bella.files.protocol;

import java.util.List;

import lombok.Data;
import lombok.Value;

public class UploadOps {
    @Data
    public static class CreateUploadOp {
        private String filename;
        private String purpose;
        private Long bytes;
        private boolean autoComplete;
        private String mimeType;
        private String spaceCode;
        private String ancestorId;
        private String metadata;
        private String description;
        private List<String> cities;
        private List<String> tags;
    }

    @Value
    public static class UploadPartOp {
        public static final long PART_SIZE_MAX = 5L * 1024 * 1024 * 1024;
        public static final int MAX_PARTS = 10000;

        int partNumber;
        long contentLength;
        Boolean isLast;
        Integer totalParts;
        Long totalBytes;

        public boolean isLastPart() {
            return Boolean.TRUE.equals(isLast);
        }

        public void validate(boolean autoComplete, Long declaredBytes, long maxBytes) {
            if(partNumber < 1 || partNumber > MAX_PARTS) {
                throw new UploadException(400, "invalid_part_number", "part_number must be between 1 and " + MAX_PARTS);
            }
            if(contentLength <= 0 || contentLength > PART_SIZE_MAX) {
                throw new UploadException(400, "invalid_part_size", "part size must be between 1 and " + PART_SIZE_MAX);
            }
            if(!autoComplete && (isLast != null || totalParts != null || totalBytes != null)) {
                throw new UploadException(400, "auto_complete_disabled", "automatic completion parameters require auto_complete");
            }
            if(!isLastPart()) {
                if(totalParts != null || totalBytes != null) {
                    throw new UploadException(400, "invalid_completion_metadata", "total_parts and total_bytes require is_last=true");
                }
                return;
            }
            if(totalParts == null || partNumber != totalParts) {
                throw new UploadException(400, "invalid_completion_metadata", "total_parts must equal part_number and be between 1 and " + MAX_PARTS);
            }
            if(totalBytes == null || totalBytes <= 0 || totalBytes > maxBytes) {
                throw new UploadException(400, "invalid_completion_metadata", "total_bytes must be between 1 and " + maxBytes);
            }
            if(declaredBytes != null && !totalBytes.equals(declaredBytes)) {
                throw new UploadException(400, "invalid_completion_metadata", "total_bytes must match the bytes declared when creating the upload");
            }
        }
    }

    @Data
    public static class CompleteUploadOp {
        private List<String> partIds;
    }
}
