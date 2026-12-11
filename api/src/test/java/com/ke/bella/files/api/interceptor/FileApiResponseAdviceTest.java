package com.ke.bella.files.api.interceptor;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.mockito.Mockito;

import com.ke.bella.files.db.repo.FileEntryRepo.EntryReadNotReadyException;
import com.ke.bella.files.protocol.CustomOpenAiError;

public class FileApiResponseAdviceTest {

    @Test
    public void mapsBrokenFileEntryPathToNotFound() {
        FileApiResponseAdvice advice = new FileApiResponseAdvice();
        EntryReadNotReadyException exception = Mockito.mock(EntryReadNotReadyException.class);

        CustomOpenAiError response = advice.handleException(exception);

        assertEquals(404, response.getCode());
    }
}
