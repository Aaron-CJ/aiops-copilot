package com.aiops.aiopscopilot.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ApiTokenAuthFilter 纯单元测试：鉴权是安全关键路径，三种 token 携带方式与拒绝分支都要覆盖。
 * <p>
 * 用 spring-test 的 MockHttpServletRequest/Response/FilterChain，不启动容器。
 * 断言依据：MockFilterChain 只有在 filterChain.doFilter 真正被调用后 getRequest() 才非 null。
 */
class ApiTokenAuthFilterTest {

    private static final String TOKEN = "secret-token-42";

    private final ApiTokenAuthFilter filter = new ApiTokenAuthFilter(TOKEN);

    private MockHttpServletRequest request() {
        return new MockHttpServletRequest("GET", "/api/chat/conversations");
    }

    private void pass(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertNotNull(chain.getRequest(), "鉴权通过时必须放行到下游");
    }

    private void blocked(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertNull(chain.getRequest(), "鉴权失败时不得放行到下游");
        assertEquals(401, response.getStatus());
        assertEquals("Bearer", response.getHeader("WWW-Authenticate"),
                "401 必须声明 Bearer 认证方案（RFC 7235）");
        assertTrue(response.getContentAsString().contains("\"code\":401"),
                "401 响应体应沿用全局 Result 结构: " + response.getContentAsString());
    }

    /** 未携带任何凭据：401 且不放行 */
    @Test
    void missingTokenYields401() throws Exception {
        blocked(request());
    }

    /** 错误 token：401（定长比较，防计时侧信道的行为由实现保证，这里验证结果语义） */
    @Test
    void wrongTokenYields401() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "Bearer wrong-token");
        blocked(request);
    }

    /** 标准携带方式：Authorization: Bearer <token> */
    @Test
    void bearerTokenPasses() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "Bearer " + TOKEN);
        pass(request);
    }

    /** RFC 7235：auth-scheme 大小写不敏感，"bearer" 小写也应接受 */
    @Test
    void bearerSchemeIsCaseInsensitive() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "bearer " + TOKEN);
        pass(request);
    }

    /** 调试友好方式：X-API-Key 头 */
    @Test
    void apiKeyHeaderPasses() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("X-API-Key", TOKEN);
        pass(request);
    }

    /**
     * 浏览器 EventSource 无法自定义请求头时的兜底：?token= 查询参数。
     * 仅对 SSE 端点放行——token 进 URL 会泄漏到访问日志/浏览器历史，不对全部 API 开放。
     */
    @Test
    void queryParamTokenPassesOnSsePaths() throws Exception {
        MockHttpServletRequest assetSse = new MockHttpServletRequest("GET", "/api/chat/assets/stream");
        assetSse.setParameter("token", TOKEN);
        pass(assetSse);

        MockHttpServletRequest conversationSse =
                new MockHttpServletRequest("GET", "/api/chat/conversations/c1234567890/stream");
        conversationSse.setParameter("token", TOKEN);
        pass(conversationSse);
    }

    /** 非 SSE 端点的 ?token= 一律拒绝：防止 token 经 URL 泄漏面扩大 */
    @Test
    void queryParamTokenRejectedOnNonSsePath() throws Exception {
        MockHttpServletRequest request = request();
        request.setParameter("token", TOKEN);
        blocked(request);
    }

    /** Bearer 值首尾空白应被容忍（手工拼头的常见失误） */
    @Test
    void bearerTokenWithSurroundingSpacesPasses() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "Bearer   " + TOKEN + "  ");
        pass(request);
    }

    /** 只有 "Bearer" 前缀没有值：视为未携带，401 */
    @Test
    void emptyBearerValueYields401() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("Authorization", "Bearer ");
        blocked(request);
    }

    /**
     * （2026-11-13）：带 context-path 部署时 requestURI 含前缀（如 /app/api/chat/assets/stream），
     * 白名单必须按 servletPath（映射后路径）匹配——否则 SSE 端点的 ?token= 兜底静默失效。
     */
    @Test
    void sseQueryTokenPathMatchesUnderContextPathDeployment() throws Exception {
        MockHttpServletRequest sseRequest = new MockHttpServletRequest("GET", "/app/api/chat/assets/stream");
        sseRequest.setServletPath("/api/chat/assets/stream");
        sseRequest.setParameter("token", TOKEN);
        pass(sseRequest);
    }

    /** Mock 环境未设 servletPath 时回退 requestURI——无 context-path 部署二者相等，行为不变 */
    @Test
    void sseQueryTokenPathFallsBackToRequestUriWhenServletPathEmpty() throws Exception {
        MockHttpServletRequest sseRequest = new MockHttpServletRequest("GET", "/api/chat/assets/stream");
        sseRequest.setParameter("token", TOKEN);
        pass(sseRequest);
    }

    /** context-path 前缀本身不构成放行理由：非 SSE 路径带任何前缀照样 401 */
    @Test
    void nonSsePathWithContextPrefixStillBlocked() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/app/api/chat/conversations");
        request.setServletPath("/api/chat/conversations");
        request.setParameter("token", TOKEN);
        blocked(request);
    }

    /**
     * 会话流式端点带路径参数（/api/chat/conversations/{id}/stream），是按前缀+后缀匹配的
     * 唯一新端点：EventSource 仍需 ?token= 兜底，其他会话端点一律只认请求头。
     */
    @Test
    void chatConversationStreamPathAcceptsQueryToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/conversations/c1234567890/stream");
        request.setParameter("token", TOKEN);
        pass(request);
    }

    /** 同一前缀下的非流式端点不得因为路径相似而放行 ?token= */
    @Test
    void chatConversationNonStreamPathsRejectQueryToken() throws Exception {
        MockHttpServletRequest list = new MockHttpServletRequest("GET", "/api/chat/conversations");
        list.setParameter("token", TOKEN);
        blocked(list);

        MockHttpServletRequest stop = new MockHttpServletRequest("POST", "/api/chat/conversations/c123/stop");
        stop.setParameter("token", TOKEN);
        blocked(stop);

        MockHttpServletRequest messages = new MockHttpServletRequest("POST", "/api/chat/conversations/c123/messages");
        messages.setParameter("token", TOKEN);
        blocked(messages);
    }

    /** 形似但不符合"前缀 + 非空 id + /stream"的路径不放行 */
    @Test
    void chatStreamLookalikePathsRejectQueryToken() throws Exception {
        MockHttpServletRequest emptyId = new MockHttpServletRequest("GET", "/api/chat/conversations//stream");
        emptyId.setParameter("token", TOKEN);
        blocked(emptyId);

        MockHttpServletRequest extraSegment = new MockHttpServletRequest("GET", "/api/chat/conversations/c123/stream/extra");
        extraSegment.setParameter("token", TOKEN);
        blocked(extraSegment);
    }

    /** 带 context-path 部署时，会话流式端点同样按 servletPath 匹配 */
    @Test
    void chatConversationStreamMatchesUnderContextPathDeployment() throws Exception {
        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/app/api/chat/conversations/c123/stream");
        request.setServletPath("/api/chat/conversations/c123/stream");
        request.setParameter("token", TOKEN);
        pass(request);
    }
}
