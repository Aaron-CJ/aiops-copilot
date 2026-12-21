package com.aiops.aiopscopilot.config;

import java.util.Set;

import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 网络暴露护栏：非回环监听 + 空 API token = 拒绝启动。
 * <p>
 * 默认 server.address=127.0.0.1，本机零配置可裸跑；一旦为了手机/局域网访问改成 0.0.0.0
 * 或某个网卡地址，就必须设置 AIOPS_API_TOKEN，否则 /api/** 的增删改（头像、会话管理、配置变更、
 * 备份）会对同网段任何人开放。显式逃生开关仅用于受信任的局域网临时调试。
 */
@NullMarked
@Component
public class NetworkExposureGuard {

    private static final Logger log = LoggerFactory.getLogger(NetworkExposureGuard.class);
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1", "[::1]");

    private final String address;
    private final String token;
    private final boolean allowLanWithoutToken;

    public NetworkExposureGuard(
            @Value("${server.address:}") String address,
            @Value("${aiops.security.token:}") String token,
            @Value("${aiops.security.allow-lan-without-token:false}") boolean allowLanWithoutToken) {
        this.address = address == null ? "" : address.trim();
        this.token = token == null ? "" : token.trim();
        this.allowLanWithoutToken = allowLanWithoutToken;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        boolean loopback = address.isEmpty() || LOOPBACK.contains(address.toLowerCase());
        if (loopback || !token.isEmpty() || allowLanWithoutToken) {
            if (!loopback && token.isEmpty()) {
                log.warn("[NetworkExposureGuard] 已显式允许无 token 的非回环监听（addr={}），仅限受信任局域网调试", address);
            }
            return;
        }
        throw new IllegalStateException("拒绝启动：server.address=" + address + " 非回环且未设置 AIOPS_API_TOKEN。 "
                + "请设置强随机令牌；临时局域网调试可显式设 aiops.security.allow-lan-without-token=true");
    }
}
