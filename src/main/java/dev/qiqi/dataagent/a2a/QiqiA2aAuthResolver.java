package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import io.agentscope.core.a2a.server.auth.*;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QiqiA2aAuthResolver implements A2aAuthResolver {
    private static final Logger log = LoggerFactory.getLogger(QiqiA2aAuthResolver.class);
    private final WatVerifier verifier;
    private final IdentityService identities;
    private final QiqiA2aProperties.Wat config;
    private final QiqiA2aIdentityProperties provisioning;
    private final String namespace;

    QiqiA2aAuthResolver(WatVerifier verifier, IdentityService identities, QiqiA2aProperties.Wat config) {
        this(verifier, identities, config, new QiqiA2aIdentityProperties(null, ""));
    }

    QiqiA2aAuthResolver(WatVerifier verifier, IdentityService identities, QiqiA2aProperties.Wat config,
                       QiqiA2aIdentityProperties provisioning) {
        this.verifier = verifier; this.identities = identities; this.config = config;
        this.provisioning = provisioning;
        this.namespace = provisioning.effectiveNamespace(config.baseUrl());
        if (!config.userMappings().isEmpty() && !provisioning.autoProvisionAgentIds().isEmpty())
            log.info("A2A independent identity provisioning takes precedence over legacy local user mappings for configured callers");
    }

    @Override public A2aAuthentication resolve(A2aAuthRequest request) {
        String token = request.getBearerToken().filter(value -> !value.isBlank())
                .orElseThrow(() -> new A2aAuthException(401, "WAT_REQUIRED", "请提供 WAT"));
        var verified = verifier.verify(token);
        if (verified == null || verified.agentId() == null || verified.agentId().isBlank()
                || verified.userId() == null || verified.userId().isBlank() || verified.userId().length() > 512)
            throw new A2aAuthException(401, "WAT_IDENTITY_MISSING", "WAT 缺少有效用户身份");
        if (!config.trustedAgentIds().contains(verified.agentId())) {
            log.warn("A2A authorization denied: CALLER_NOT_ALLOWED");
            throw new A2aAuthException(403, "CALLER_NOT_ALLOWED", "调用方尚未获准访问 Qiqi");
        }
        UserIdentity user;
        if (provisioning.autoProvisionAgentIds().contains(verified.agentId())) {
            try {
                user = identities.provisionExternalUser(namespace, verified.userId())
                        .orElseThrow(() -> denied("USER_INACTIVE", "Qiqi 用户已停用"));
            } catch (IllegalStateException error) {
                log.warn("A2A authorization unavailable: IDENTITY_STORE_UNAVAILABLE");
                throw new A2aAuthException(503, "IDENTITY_STORE_UNAVAILABLE", "Qiqi 身份存储暂不可用");
            }
        } else {
            String username = config.userMappings().get(verified.userId());
            if (username == null) username = config.userMappings().get(verified.agentId() + ":*");
            if (username == null) username = verified.userId();
            user = identities.findActiveByUsername(username)
                    .orElseThrow(() -> denied("USER_NOT_PROVISIONED", "用户尚未配置 Qiqi 数据权限"));
        }
        // Length framing prevents ambiguous pairs; the username is not the caller's common agentId.
        String owner = "wat-user:" + LocalWorkspace.key(namespace.length() + ":" + namespace
                + verified.userId().length() + ":" + verified.userId());
        var principal = A2aPrincipal.authenticated(owner, Map.of("watUserId", verified.userId(),
                "agentId", verified.agentId(), "identityNamespace", namespace));
        return A2aAuthentication.delegated(principal, Long.toString(user.id()));
    }

    private static A2aAuthException denied(String code, String message) {
        log.warn("A2A authorization denied: {}", code);
        return new A2aAuthException(403, code, message);
    }
}
