package com.aiops.aiopscopilot.common.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.MapBindingResult;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.common.result.ResultCode;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GlobalExceptionHandler 的 HTTP 语义单测（2026-11-13）。
 * <p>
 * 背景：405/406/415 与坏 JSON 请求体此前都落入 {@code handleException(Exception)} 兜底
 * 误报 500——错误监控被污染，客户端也无法区分"服务坏了"与"请求姿势不对"。
 * handler 是普通方法，直接调用断言 Result.code 即可（@ResponseStatus 由 Spring MVC
 * 按注解生效，状态码与 body.code 保持一致）。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    /** 对只读端点发 POST：405，不再误报 500 */
    @Test
    void methodNotSupportedYields405() {
        Result<Void> r = handler.handleMethodNotSupported(
                new HttpRequestMethodNotSupportedException("POST"));
        assertEquals(405, r.getCode());
    }

    /** Accept 头与响应类型不匹配：406 */
    @Test
    void mediaTypeNotAcceptableYields406() {
        Result<Void> r = handler.handleMediaTypeNotAcceptable(
                new HttpMediaTypeNotAcceptableException("text/event-stream"));
        assertEquals(406, r.getCode());
    }

    /** Content-Type 不匹配：415 */
    @Test
    void mediaTypeNotSupportedYields415() {
        Result<Void> r = handler.handleMediaTypeNotSupported(
                new HttpMediaTypeNotSupportedException("text/plain"));
        assertEquals(415, r.getCode());
    }

    /** 坏 JSON 请求体：400（参数类问题），不再落 500 兜底 */
    @Test
    void unreadableBodyYields400() {
        // 构造器形参在 Spring 7 的 @NullMarked 契约下非 null；用 mock 而非 null/cast，
        // 与真实 MVC 抛出的形态一致（handler 只读 message，不会触碰该对象）
        Result<Void> r = handler.handleHttpMessageNotReadable(
                new HttpMessageNotReadableException("JSON 解析失败", mock(HttpInputMessage.class)));
        assertEquals(400, r.getCode());
        assertFalse(r.isSuccess());
    }

    /**
     * 请求参数字节无法按 UTF-8 解码（如客户端用 GBK 发中文）：400，不再落 500 兜底
     * （2026-11-14 实测发现：GBK 字节经 Tomcat 参数解码 → InvalidParameterException →
     * 兜底误报 500"系统内部错误"，客户端无法区分"请求姿势不对"与"服务坏了"）。
     */
    @Test
    void invalidParameterEncodingYields400() {
        Result<Void> r = handler.handleInvalidParameterEncoding(
                new org.apache.tomcat.util.http.InvalidParameterException(
                        "Character decoding failed. Parameter [message] has been ignored."));
        assertEquals(400, r.getCode());
        assertFalse(r.isSuccess());
        assertTrue(r.getMessage().contains("UTF-8"), r.getMessage());
    }

    /**
     * 客户端断开（SSE 流式中断，2026-11-14 断连实测）：静默完成（void 返回，不向死连接
     * 回写）——此前落 500 兜底产生"系统未知异常" ERROR + handler 二次失败双重噪音。
     */
    @Test
    void clientDisconnectIsHandledSilently() {
        assertDoesNotThrow(() -> handler.handleClientDisconnect(
                new AsyncRequestNotUsableException("Connection reset by peer")));
    }

    /**
     * 普通响应写出时客户端提前断开（Tomcat ClientAbortException，2026-12-05 启动实测）：
     * 响应通道已不可用，静默完成，不再落兜底 handler 误报“系统未知异常”并二次回写失败。
     */
    @Test
    void clientAbortIsHandledSilently() {
        assertDoesNotThrow(() -> handler.handleClientAbort(
                new org.apache.catalina.connector.ClientAbortException("Connection reset by peer")));
    }

    /** 业务异常：code 与文案原样透传给 body（HTTP 状态恒 200，语义看 body.code） */
    @Test
    void businessExceptionPassesCodeAndMessageThrough() {
        Result<Void> r = handler.handleBusinessException(new BusinessException(409, "该对话正在生成中"));

        assertEquals(409, r.getCode());
        assertEquals("该对话正在生成中", r.getMessage());
        assertFalse(r.isSuccess());
    }

    /** 上传超过容器上限：HTTP 413（@ResponseStatus），body 内是面向用户的 400 文案 */
    @Test
    void uploadTooLargeYieldsUserReadableMessage() {
        Result<Void> r = handler.handleUploadTooLarge(new MaxUploadSizeExceededException(100L * 1024 * 1024));

        assertFalse(r.isSuccess());
        assertEquals(400, r.getCode(), "body code 必须是前端约定的 400");
        assertTrue(r.getMessage().contains("13MB"), r.getMessage());
        assertTrue(r.getMessage().contains("10MB"), r.getMessage());
    }

    /** 缺少必填参数：400，文案带上参数名 */
    @Test
    void missingParameterYields400WithParamName() {
        Result<Void> r = handler.handleMissingParameterException(
                new MissingServletRequestParameterException("message", "String"));

        assertEquals(400, r.getCode());
        assertTrue(r.getMessage().contains("message"), r.getMessage());
    }

    /** 参数类型不匹配（如 ?mb=abc 传给 int）：400，文案带上参数名 */
    @Test
    void typeMismatchYields400WithParamName() {
        MethodArgumentTypeMismatchException e = mock(MethodArgumentTypeMismatchException.class);
        when(e.getName()).thenReturn("mb");

        Result<Void> r = handler.handleTypeMismatchException(e);

        assertEquals(400, r.getCode());
        assertTrue(r.getMessage().contains("mb"), r.getMessage());
    }

    /** 静态资源不存在（浏览器自动请求 favicon.ico）：404 */
    @Test
    void missingStaticResourceYields404() {
        Result<Void> r = handler.handleNoResourceFoundException(
                new NoResourceFoundException(HttpMethod.GET, "favicon.ico", "No static resource favicon.ico."));

        assertEquals(404, r.getCode());
    }

    /** 参数校验失败（@Valid）：400，文案取第一个字段错误 */
    @Test
    void validationFailureYields400WithFirstFieldError() {
        // MapBindingResult 允许任意字段名（BeanPropertyBindingResult 会因目标对象没有该属性而拒绝）
        MapBindingResult bindingResult = new MapBindingResult(new java.util.HashMap<>(), "request");
        bindingResult.rejectValue("message", "NotBlank", "消息不能为空");
        BindException e = new BindException(bindingResult);

        Result<Void> r = handler.handleValidationException(e);

        assertEquals(400, r.getCode());
        assertEquals("message: 消息不能为空", r.getMessage());
    }

    /** 未知异常：500 兜底，不再向客户端泄露异常细节 */
    @Test
    void unknownExceptionYields500() {
        Result<Void> r = handler.handleException(new RuntimeException("boom"));

        assertEquals(500, r.getCode());
        assertFalse(r.isSuccess());
        assertEquals(ResultCode.INTERNAL_ERROR.getMessage(), r.getMessage());
    }
}
