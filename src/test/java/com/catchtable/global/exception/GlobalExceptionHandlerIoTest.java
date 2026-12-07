package com.catchtable.global.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerIoTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void brokenPipeOnEventStreamEndsWithoutBody() {
        var response = new MockHttpServletResponse();
        response.setContentType("text/event-stream");
        assertThat(handler.handleIo(new IOException("Broken pipe"), response)).isNull();
    }

    @Test
    void disconnectedAsyncRequestEndsWithoutBody() {
        assertThat(handler.handleIo(new AsyncRequestNotUsableException("client gone"),
                new MockHttpServletResponse())).isNull();
    }

    @Test
    void otherIoFailureStaysInternalError() {
        var response = new MockHttpServletResponse();
        response.setContentType("application/json");
        var result = handler.handleIo(new IOException("disk"), response);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(result.getBody()).isNotNull();
    }
}
