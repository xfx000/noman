package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import io.agentscope.core.a2a.server.auth.*;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QiqiA2aAuthResolver implements A2aAuthResolver {
    private static final Logger log = LoggerFactory.getLogger(QiqiA2aAuthResolver.class);
    private final WatVerifier verifier;
    private final IdentityService identities;
    private final QiqiA2aProperties.Wat config;

    QiqiA2aAuthResolver(WatVerifier verifier, IdentityService identities, QiqiA2aProperties.Wat config) {
        this.verifier = verifier; this.identities = identities; this.config = config;
        if (config.userMappings().containsKey("fsb:0:*"))
            log.warn("A2A authorization policy: all fsb:0 users map to a configured local identity");
    }

    @Override public A2aAuthentication resolve(A2aAuthRequest request) {
        String token = request.getBearerToken().filter(value -> !value.isBlank())
                .orElseThrow(() -> new A2aAuthException(401, "WAT_REQUIRED", "请提供 WAT"));
        var verified = verifier.verify(token);
        if (!config.trustedAgentIds().contains(verified.agentId())) {
            log.warn("A2A authorization denied: CALLER_NOT_ALLOWED");
            throw new A2aAuthException(403, "CALLER_NOT_ALLOWED", "调用方尚未获准访问 Qiqi");
        }
        String username = config.userMappings().get(verified.userId());
        if (username == null) username = config.userMappings().get(verified.agentId() + ":*");
        if (username == null) username = verified.userId();
        var user = identities.findActiveByUsername(username)
                .orElseThrow(() -> {
                    log.warn("A2A authorization denied: USER_NOT_PROVISIONED");
                    return new A2aAuthException(403, "USER_NOT_PROVISIONED", "用户尚未配置 Qiqi 数据权限");
                });
        var principal = A2aPrincipal.authenticated(verified.agentId(), Map.of("watUserId", verified.userId()));
        return A2aAuthentication.delegated(principal, Long.toString(user.id()));
    }
}
