package com.agent.web;

import com.agent.agent.WorkOrderAgent;
import com.agent.auth.security.LoginUser;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.Map;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final WorkOrderAgent workOrderAgent;

    public ChatController(WorkOrderAgent workOrderAgent) {
        this.workOrderAgent = workOrderAgent;
    }

    @PostMapping
    public Map<String, String> chat(@RequestBody ChatRequest request, Authentication auth) {
        Identity identity = resolveIdentity(auth, request.userId());
        String reply = workOrderAgent.chat(identity.conversationId(), identity.username(), request.message());
        return Map.of("reply", reply);
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStream(@RequestBody ChatRequest request, Authentication auth) {
        Identity identity = resolveIdentity(auth, request.userId());
        return workOrderAgent.chatStream(identity.conversationId(), identity.username(), request.message())
                .concatWithValues("[DONE]");
    }

    /**
     * 身份解析：
     * <ul>
     *   <li>优先取 JWT 里的登录用户（principal 为 {@link LoginUser}）；</li>
     *   <li>未登录时兼容前端传的 userId（仅便于本地联调，生产环境应关闭）。</li>
     * </ul>
     * conversationId 用 {@code user_<id>}，与已有记忆数据保持一致；
     * username 用于注入 Prompt 和工具上下文，是业务系统里的真实用户标识。
     */
    private Identity resolveIdentity(Authentication auth, String requestUserId) {
        if (auth != null && auth.getPrincipal() instanceof LoginUser user) {
            return new Identity(user.conversationId(), user.username());
        }
        String fallback = (requestUserId != null && !requestUserId.isBlank()) ? requestUserId : "anonymous";
        return new Identity(fallback, null);
    }

    record ChatRequest(String userId, String message) {}

    record Identity(String conversationId, String username) {}
}
