package com.ke.bella.files.protocol;

import lombok.Getter;

@Getter
public class UploadException extends IllegalArgumentException {
    private final int httpStatus;
    private final String errorCode;
    private UploadPart part;
    private String uploadStatus;

    public UploadException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public void attachUploadPart(UploadPart part, String uploadStatus) {
        this.part = part;
        this.uploadStatus = uploadStatus;
    }
}
