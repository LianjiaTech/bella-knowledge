package com.ke.bella.files.service.storage;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.util.List;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

public class S3StorageMultipartTest {
    @Test
    public void replacementEtagFromListingIsUsedForStorageCompletion() {
        S3Client client = mock(S3Client.class);
        S3StorageService storage = mock(S3StorageService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(storage, "s3Client", client);
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
                UploadPartResponse.builder().eTag("\"old\"").build(), UploadPartResponse.builder().eTag("\"replacement\"").build());
        when(client.listParts(any(ListPartsRequest.class))).thenReturn(ListPartsResponse.builder()
                .parts(Part.builder().partNumber(1).size(2L).eTag("\"replacement\"").build()).build());

        assertEquals("\"old\"", storage.uploadPart("bucket", "object", "multipart", 1, new ByteArrayInputStream(new byte[1]), 1));
        assertEquals("\"replacement\"", storage.uploadPart("bucket", "object", "multipart", 1, new ByteArrayInputStream(new byte[2]), 2));
        List<StoragePart> parts = storage.listParts("bucket", "object", "multipart");
        storage.completeMultipartUpload("bucket", "object", "multipart", parts);

        ArgumentCaptor<CompleteMultipartUploadRequest> request = ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        verify(client).completeMultipartUpload(request.capture());
        assertEquals("multipart", request.getValue().uploadId());
        CompletedPart completed = request.getValue().multipartUpload().parts().get(0);
        assertEquals(Integer.valueOf(1), completed.partNumber());
        assertEquals("\"replacement\"", completed.eTag());
    }
}
