package com.ke.bella.files.db.repo;

import static com.ke.bella.files.db.Tables.FILE_UPLOAD;

import java.time.LocalDateTime;

import javax.annotation.Resource;

import org.apache.commons.lang3.StringUtils;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

import com.ke.bella.files.db.tables.pojos.FileUploadDB;
import com.ke.bella.files.enums.UploadStatus;
import com.ke.bella.files.utils.BellaContextHelper;

@Component
public class FileUploadRepo implements BaseRepo {
    @Resource
    private DSLContext db;

    public FileUploadDB insert(FileUploadDB row) {
        LocalDateTime now = LocalDateTime.now();
        Long userId = BellaContextHelper.getOperatorUserId();
        row.setCuid(userId == null ? 0L : userId);
        row.setCuName(StringUtils.defaultString(BellaContextHelper.getOperatorUserName()));
        row.setCtime(now);
        row.setMtime(now);
        db.insertInto(FILE_UPLOAD)
                .set(FILE_UPLOAD.UPLOAD_ID, row.getUploadId()).set(FILE_UPLOAD.SPACE_CODE, row.getSpaceCode())
                .set(FILE_UPLOAD.AK_CODE, row.getAkCode()).set(FILE_UPLOAD.FILE_ID, row.getFileId())
                .set(FILE_UPLOAD.FILENAME, row.getFilename()).set(FILE_UPLOAD.EXTENSION, row.getExtension())
                .set(FILE_UPLOAD.PURPOSE, row.getPurpose()).set(FILE_UPLOAD.MIME_TYPE, row.getMimeType())
                .set(FILE_UPLOAD.TYPE, row.getType()).set(FILE_UPLOAD.CHARSET, row.getCharset())
                .set(FILE_UPLOAD.BUCKET, row.getBucket()).set(FILE_UPLOAD.PATH, row.getPath())
                .set(FILE_UPLOAD.DECLARED_BYTES, row.getDeclaredBytes()).set(FILE_UPLOAD.STORAGE_UPLOAD_ID, row.getStorageUploadId())
                .set(FILE_UPLOAD.AUTO_COMPLETE, row.getAutoComplete())
                .set(FILE_UPLOAD.UPLOADED_PARTS, row.getUploadedParts() == null ? 0 : row.getUploadedParts())
                .set(FILE_UPLOAD.ANCESTOR_ID, row.getAncestorId()).set(FILE_UPLOAD.METADATA, row.getMetadata())
                .set(FILE_UPLOAD.DESCRIPTION, row.getDescription()).set(FILE_UPLOAD.CITIES, row.getCities())
                .set(FILE_UPLOAD.TAGS, row.getTags()).set(FILE_UPLOAD.STATUS, row.getStatus())
                .set(FILE_UPLOAD.EXPIRES_AT, row.getExpiresAt()).set(FILE_UPLOAD.CUID, row.getCuid())
                .set(FILE_UPLOAD.CU_NAME, row.getCuName()).set(FILE_UPLOAD.CTIME, now).set(FILE_UPLOAD.MTIME, now)
                .execute();
        return queryByUploadId(row.getUploadId(), row.getSpaceCode());
    }

    public FileUploadDB queryByUploadId(String uploadId, String spaceCode) {
        return db.selectFrom(FILE_UPLOAD).where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId).and(FILE_UPLOAD.SPACE_CODE.eq(spaceCode)))
                .fetchOneInto(FileUploadDB.class);
    }

    public boolean casStatus(String uploadId, String from, String to) {
        return db.update(FILE_UPLOAD).set(FILE_UPLOAD.STATUS, to).set(FILE_UPLOAD.MTIME, LocalDateTime.now())
                .where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId).and(FILE_UPLOAD.STATUS.eq(from))).execute() > 0;
    }

    public boolean recordCompletionMetadata(String uploadId, int parts, long bytes) {
        LocalDateTime now = LocalDateTime.now();
        return db.update(FILE_UPLOAD).set(FILE_UPLOAD.EXPECTED_PARTS, parts).set(FILE_UPLOAD.EXPECTED_BYTES, bytes)
                .set(FILE_UPLOAD.MTIME, now)
                .where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId).and(FILE_UPLOAD.STATUS.eq(UploadStatus.PENDING.getValue()))
                        .and(FILE_UPLOAD.EXPIRES_AT.ge(now))
                        .and(FILE_UPLOAD.EXPECTED_PARTS.isNull()).and(FILE_UPLOAD.EXPECTED_BYTES.isNull())).execute() == 1;
    }

    public void incrementUploadedParts(String uploadId) {
        db.update(FILE_UPLOAD).set(FILE_UPLOAD.UPLOADED_PARTS, FILE_UPLOAD.UPLOADED_PARTS.plus(1))
                .set(FILE_UPLOAD.MTIME, LocalDateTime.now())
                .where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId).and(FILE_UPLOAD.STATUS.eq(UploadStatus.PENDING.getValue()))).execute();
    }

    public boolean startCompletion(String uploadId, Integer expectedParts, Long expectedBytes) {
        return db.update(FILE_UPLOAD).set(FILE_UPLOAD.STATUS, UploadStatus.COMPLETING.getValue()).set(FILE_UPLOAD.MTIME, LocalDateTime.now())
                .where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId).and(FILE_UPLOAD.STATUS.eq(UploadStatus.PENDING.getValue()))
                        .and(expectedParts == null ? FILE_UPLOAD.EXPECTED_PARTS.isNull() : FILE_UPLOAD.EXPECTED_PARTS.eq(expectedParts))
                        .and(expectedBytes == null ? FILE_UPLOAD.EXPECTED_BYTES.isNull() : FILE_UPLOAD.EXPECTED_BYTES.eq(expectedBytes))).execute() == 1;
    }

    public void bindFileId(String uploadId, String fileId) {
        db.update(FILE_UPLOAD).set(FILE_UPLOAD.FILE_ID, fileId).set(FILE_UPLOAD.STATUS, UploadStatus.COMPLETED.getValue())
                .set(FILE_UPLOAD.MTIME, LocalDateTime.now()).where(FILE_UPLOAD.UPLOAD_ID.eq(uploadId)).execute();
    }
}
