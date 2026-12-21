package com.aiops.aiopscopilot.common.exception;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 回归测试：GlobalExceptionHandler 的 @ResponseStatus 是否真的落到 HTTP 响应上。
 * <p>
 * 之前的 GlobalExceptionHandlerTest 只直接调用 handler 方法断言返回值，能抓到"body code 写错"，
 * 但抓不到"注解漏写/写错导致所有异常都回 200"——后者必须走 MockMvc 的 Spring MVC 异常处理链。
 */
class GlobalExceptionHandlerHttpStatusTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new BoomController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void businessExceptionKeepsHttp200WithBodyCode() throws Exception {
        mockMvc.perform(get("/boom/business"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("演示冲突"));
    }

    @Test
    void uploadTooLargeReturns413Not500() throws Exception {
        mockMvc.perform(get("/boom/upload"))
                .andExpect(status().is(413))
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void unsupportedMethodReturns405() throws Exception {
        mockMvc.perform(get("/boom/method"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(405));
    }

    @Test
    void unacceptableResponseTypeReturns406() throws Exception {
        mockMvc.perform(get("/boom/not-acceptable"))
                .andExpect(status().isNotAcceptable())
                .andExpect(jsonPath("$.code").value(406));
    }

    @Test
    void unsupportedRequestTypeReturns415() throws Exception {
        mockMvc.perform(get("/boom/unsupported"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(415));
    }

    @Test
    void unknownExceptionReturns500() throws Exception {
        mockMvc.perform(get("/boom/unknown"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500));
    }

    @RestController
    static class BoomController {

        @GetMapping("/boom/business")
        String business() {
            throw new BusinessException(409, "演示冲突");
        }

        @GetMapping("/boom/upload")
        String upload() {
            throw new MaxUploadSizeExceededException(1024);
        }

        @GetMapping("/boom/method")
        String method() throws Exception {
            throw new HttpRequestMethodNotSupportedException("DELETE");
        }

        @GetMapping("/boom/not-acceptable")
        String notAcceptable() throws Exception {
            throw new HttpMediaTypeNotAcceptableException("仅支持 text/event-stream");
        }

        @GetMapping("/boom/unsupported")
        String unsupported() throws Exception {
            throw new HttpMediaTypeNotSupportedException("application/xml");
        }

        @GetMapping("/boom/unknown")
        String unknown() {
            throw new IllegalStateException("boom");
        }
    }
}
