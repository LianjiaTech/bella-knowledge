package com.ke.bella.files.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Upload session status enumeration
 */
@Getter
@AllArgsConstructor
public enum UploadStatus {

    PENDING("PENDING"),
    COMPLETING("COMPLETING"),
    COMPLETED("COMPLETED"),
    CANCELLED("CANCELLED");

    private final String value;

    public boolean is(String status) {
        return value.equals(status);
    }
}
