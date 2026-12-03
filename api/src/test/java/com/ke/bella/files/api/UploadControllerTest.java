package com.ke.bella.files.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.Before;
import org.junit.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategy;
import com.ke.bella.files.api.interceptor.FileApiResponseAdvice;
import com.ke.bella.files.protocol.Upload;
import com.ke.bella.files.protocol.UploadException;
import com.ke.bella.files.protocol.UploadPart;
import com.ke.bella.files.service.UploadService;

public class UploadControllerTest {
    private static final String ID = "upload-1";

    private MockMvc mockMvc;
    private UploadService uploadService;

    @Before
    public void setup() {
        uploadService = mock(UploadService.class);
        UploadController controller = new UploadController();
        ReflectionTestUtils.setField(controller, "uploadService", uploadService);

        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setPropertyNamingStrategy(PropertyNamingStrategy.SNAKE_CASE);

        mockMvc = MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(new FileApiResponseAdvice())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @Test
    public void getReturnsSessionStatusWithoutFile() throws Exception {
        when(uploadService.get(ID)).thenReturn(Upload.builder().id(ID).status("expired").build());

        mockMvc.perform(get("/v1/uploads/{uploadId}", ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ID))
                .andExpect(jsonPath("$.status").value("expired"))
                .andExpect(jsonPath("$.file").doesNotExist());
    }

    @Test
    public void partFailureExposesStoredPartAndSessionStatus() throws Exception {
        UploadPart part = UploadPart.builder().id("part_1_etag").uploadId(ID).partNumber(1).size(11L).etag("etag").build();
        UploadException error = new UploadException(409, "file_already_exists", "file already exists: a.txt");
        error.attachUploadPart(part, "pending");
        when(uploadService.uploadPart(eq(ID), any(), any())).thenThrow(error);

        mockMvc.perform(multipart("/v1/uploads/{uploadId}/parts", ID)
                .file(new MockMultipartFile("data", "a.bin", "application/octet-stream", new byte[] { 1 }))
                .param("part_number", "1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.upload_status").value("pending"))
                .andExpect(jsonPath("$.part.part_number").value(1))
                .andExpect(jsonPath("$.part.etag").value("etag"));
    }

    @Test
    public void nonNumericPartNumberIsBadRequest() throws Exception {
        mockMvc.perform(multipart("/v1/uploads/{uploadId}/parts", ID)
                .file(new MockMultipartFile("data", "a.bin", "application/octet-stream", new byte[] { 1 }))
                .param("part_number", "abc"))
                .andExpect(status().isBadRequest());

        org.mockito.Mockito.verify(uploadService, org.mockito.Mockito.never()).uploadPart(anyString(), any(), any());
    }
}
