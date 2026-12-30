package com.ke.bella.files.service;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import com.ke.bella.files.db.repo.FileRepo;
import com.ke.bella.files.db.tables.pojos.FileDB;
import com.ke.bella.files.db.tables.pojos.FileProgressDB;
import com.ke.bella.files.protocol.UpdateProgressRequestData;

public class FileServiceProgressTest {
    private FileService fileService;
    private FileRepo fileRepo;

    @Before
    public void setup() {
        fileService = new FileService();
        fileRepo = Mockito.mock(FileRepo.class);
        ReflectionTestUtils.setField(fileService, "fileRepo", fileRepo);
    }

    @Test
    public void duplicateProgressInsertFallsBackToUpdate() {
        FileDB file = new FileDB();
        file.setFileId("file-1");
        UpdateProgressRequestData data = UpdateProgressRequestData.builder()
                .status("running")
                .message("halfway")
                .percent(50)
                .build();
        when(fileRepo.queryProgress("file-1", "parse")).thenReturn(null);
        Mockito.doThrow(new DuplicateKeyException("duplicate progress"))
                .when(fileRepo).insertProgress("file-1", "parse", "running", "halfway", 50);

        fileService.updateProgress(data, file, "parse");

        verify(fileRepo).updateProgress("file-1", "parse", "running", "halfway", 50);
    }

    @Test
    public void existingProgressUsesUpdate() {
        FileDB file = new FileDB();
        file.setFileId("file-1");
        UpdateProgressRequestData data = UpdateProgressRequestData.builder()
                .status("done")
                .message("complete")
                .percent(100)
                .build();
        when(fileRepo.queryProgress("file-1", "parse")).thenReturn(Mockito.mock(FileProgressDB.class));

        fileService.updateProgress(data, file, "parse");

        verify(fileRepo).updateProgress("file-1", "parse", "done", "complete", 100);
    }
}
