package com.aiops.aiopscopilot.service.chat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.jspecify.annotations.NullMarked;
import org.springframework.stereotype.Component;

import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.common.result.ResultCode;
import com.aiops.aiopscopilot.service.chat.Conversation.Mode;

/**
 * 会话存储：进程内、有界、按最近访问淘汰。
 * <p>
 * 为什么不落库 / 不用 Redis：会话是高频增量写（生成中每 200ms 写回）且有
 * 10 分钟撤销 / 24h 空闲淘汰的临时语义，保持在进程内最轻；
 * 巡检事件、诊断任务与反馈则已落本地 JSON 快照，重启可恢复。代价是重启后会话丢失——
 * 前端对此的处理是：拉取 404 时静默回到新对话，而不是报错卡死。
 * <p>
 * 会话放在服务端而不是浏览器 localStorage 的原因：手机与电脑要看到<b>同一份</b>对话；
 * 刷新页面、换设备、清缓存都不丢；正在生成的内容按 200ms 节流写回，另一台设备刷新也能接着看。
 * <p>
 * 三条回收规则（都在 {@link #sweep()} 里，懒执行，不另起线程）：
 * <ul>
 * <li>软删除 10 分钟内可撤销，到期才真正移除；</li>
 * <li>空闲 24 小时的会话移除（生成中的不动）；</li>
 * <li>超过 {@value #MAX_CONVERSATIONS} 时淘汰最久未访问的会话（生成中的不动）。</li>
 * </ul>
 * LinkedHashMap 用访问序（accessOrder=true），淘汰顺序即"最近打开"顺序。
 * 本地单实例部署，读写量级为手动点击，整表加锁足够。
 */
@NullMarked
@Component
public class ConversationStore {

    static final int MAX_CONVERSATIONS = 60;
    static final Duration UNDO_TTL = Duration.ofMinutes(10);
    static final Duration IDLE_TTL = Duration.ofHours(24);

    private final Clock clock;
    private final Map<String, Conversation> conversations = new LinkedHashMap<>(32, 0.75f, true);

    public ConversationStore() {
        this(Clock.systemDefaultZone());
    }

    ConversationStore(Clock clock) {
        this.clock = clock;
    }

    public synchronized Conversation create(Mode mode, boolean deep) {
        sweep();
        String id;
        do {
            id = "c" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        } while (conversations.containsKey(id));
        Conversation conversation = new Conversation(id, mode, deep, clock.instant());
        conversations.put(id, conversation);
        evictOverflow();
        return conversation;
    }

    /** 取会话；不存在或已进回收站一律 404（回收站里的只能经 restore 取回） */
    public synchronized Conversation require(String id) {
        Conversation conversation = conversations.get(id);
        if (conversation == null || conversation.isDeleted()) {
            throw new BusinessException(ResultCode.NOT_FOUND, "对话不存在或已被删除");
        }
        // 读取路径也收敛一次残留的 streaming 占位：进程内状态漂移时，前端才不会永远停在"生成中"
        conversation.settleStaleStreaming();
        return conversation;
    }

    public synchronized List<Conversation> list() {
        sweep();
        List<Conversation> visible = new ArrayList<>();
        for (Conversation conversation : conversations.values()) {
            if (!conversation.isDeleted()) {
                conversation.settleStaleStreaming();
                visible.add(conversation);
            }
        }
        visible.sort(Comparator.comparing(Conversation::updatedAt).reversed());
        return visible;
    }

    /** 用户显式打开会话：刷新最近活动时间，使列表按最近打开排序。 */
    public synchronized void touch(String id) {
        require(id).touch(clock.instant());
    }

    public synchronized int size() {
        return conversations.size();
    }

    /** 删除进回收站（可撤销 10 分钟）；幂等：重复删除不报错 */
    public synchronized void delete(String id) {
        Conversation conversation = conversations.get(id);
        if (conversation == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "对话不存在或已被删除");
        }
        conversation.ensureIdle();
        // 已在回收站则保持原删除时间：真正的幂等，重复点击不延长撤销窗口
        if (conversation.isDeleted()) {
            return;
        }
        conversation.delete(clock.instant());
    }

    /** 从回收站恢复；过期（已被清理）或本来就没删除的按 404 处理 */
    public synchronized Conversation restore(String id) {
        Conversation conversation = conversations.get(id);
        if (conversation == null || !conversation.isDeleted()) {
            throw new BusinessException(ResultCode.NOT_FOUND, "该对话已无法恢复（超过可撤销时间）");
        }
        conversation.restore();
        conversation.touch(clock.instant());
        return conversation;
    }

    /** 回收过期软删除、长期空闲的会话 */
    private void sweep() {
        long nowMs = clock.millis();
        Iterator<Conversation> iterator = conversations.values().iterator();
        while (iterator.hasNext()) {
            Conversation conversation = iterator.next();
            long deletedAt = conversation.deletedAtMs();
            if (deletedAt >= 0) {
                if (nowMs - deletedAt >= UNDO_TTL.toMillis()) {
                    iterator.remove();
                }
                continue;
            }
            boolean idle = nowMs - conversation.updatedAt().toEpochMilli() >= IDLE_TTL.toMillis();
            if (idle && !conversation.isGenerating()) {
                iterator.remove();
            }
        }
    }

    /** 超出上限时淘汰最久未访问的会话（访问序迭代的第一条即最久未访问） */
    private void evictOverflow() {
        if (conversations.size() <= MAX_CONVERSATIONS) {
            return;
        }
        Iterator<Conversation> iterator = conversations.values().iterator();
        while (conversations.size() > MAX_CONVERSATIONS && iterator.hasNext()) {
            Conversation oldest = iterator.next();
            if (!oldest.isGenerating()) {
                iterator.remove();
            }
        }
    }
}
