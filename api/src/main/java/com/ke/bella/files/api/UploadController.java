package com.ke.bella.files.api;

import java.io.IOException;
import java.io.InputStream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.ke.bella.files.annotations.FileAPI;
import com.ke.bella.files.db.tables.pojos.FileUploadDB;
import com.ke.bella.files.protocol.OpenapiListResponse;
import com.ke.bella.files.protocol.Upload;
import com.ke.bella.files.protocol.UploadException;
import com.ke.bella.files.protocol.UploadOps.CompleteUploadOp;
import com.ke.bella.files.protocol.UploadOps.CreateUploadOp;
import com.ke.bella.files.protocol.UploadOps.UploadPartOp;
import com.ke.bella.files.protocol.UploadPart;
import com.ke.bella.files.service.UploadService;

@FileAPI
@RestController
@RequestMapping("/v1/uploads")
public class UploadController {
    @Autowired
    private UploadService uploadService;

    @PostMapping
    public Upload create(@RequestBody CreateUploadOp op) {
        return uploadService.create(op);
    }

    @PostMapping("/{upload_id}/parts")
    public UploadPart uploadPart(@PathVariable("upload_id") String uploadId,
            @RequestParam("data") MultipartFile data,
            @RequestParam("part_number") int partNumber,
            @RequestParam(value = "is_last", required = false) Boolean isLast,
            @RequestParam(value = "total_parts", required = false) Integer totalParts,
            @RequestParam(value = "total_bytes", required = false) Long totalBytes) throws IOException {
        FileUploadDB session = uploadService.loadSession(uploadId);
        boolean autoComplete = Boolean.TRUE.equals(session.getAutoComplete());
        UploadPartOp op = new UploadPartOp(partNumber, data.getSize(), isLast, totalParts, totalBytes);
        op.validate(autoComplete, UploadService.isDeclared(session) ? session.getDeclaredBytes() : null, uploadService.getMaxBytes());
        if(op.isLastPart()) {
            uploadService.recordCompletionMetadata(session, totalParts, totalBytes);
        }
        UploadPart part;
        try (InputStream input = data.getInputStream()) {
            part = uploadService.uploadPart(uploadId, partNumber, op.getContentLength(), input);
        }
        try {
            Upload upload = autoComplete ? uploadService.tryComplete(uploadId) : uploadService.get(uploadId);
            part.setUploadStatus(upload.getStatus());
        } catch (UploadException exception) {
            String uploadStatus = null;
            try {
                uploadStatus = uploadService.get(uploadId).getStatus();
            } catch (RuntimeException ignored) {
            }
            part.setUploadStatus(uploadStatus);
            exception.attachUploadPart(part, uploadStatus);
            throw exception;
        }
        return part;
    }

    @GetMapping("/{upload_id}")
    public Upload get(@PathVariable("upload_id") String uploadId) {
        return uploadService.get(uploadId);
    }

    @PostMapping("/{upload_id}/complete")
    public Upload complete(@PathVariable("upload_id") String uploadId,
            @RequestBody(required = false) CompleteUploadOp op) {
        return uploadService.complete(uploadId, op);
    }

    @PostMapping("/{upload_id}/cancel")
    public Upload cancel(@PathVariable("upload_id") String uploadId) {
        return uploadService.cancel(uploadId);
    }

    @GetMapping("/{upload_id}/parts")
    public OpenapiListResponse<UploadPart> listParts(@PathVariable("upload_id") String uploadId) {
        return new OpenapiListResponse<>(uploadService.listParts(uploadId), "list", null, false);
    }
}
