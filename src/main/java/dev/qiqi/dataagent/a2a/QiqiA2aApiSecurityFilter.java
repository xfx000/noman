package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import io.agentscope.core.a2a.server.auth.*;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Prevent the demo identity header from bypassing WAT through file/evidence/native chat endpoints. */
@Component
@Order(-100)
@ConditionalOnProperty(name = "qiqi.a2a.enabled", havingValue = "true")
final class QiqiA2aApiSecurityFilter implements WebFilter {
    private final A2aAuthResolver auth;
    private final IdentityService identities;
    QiqiA2aApiSecurityFilter(A2aAuthResolver auth, IdentityService identities) { this.auth = auth; this.identities = identities; }
    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!path.equals("/api") && !path.startsWith("/api/")) return chain.filter(exchange);
        if (path.equals("/api/settings") || path.startsWith("/api/settings/")) {
            exchange.getResponse().setStatusCode(HttpStatusCode.valueOf(403));
            return exchange.getResponse().setComplete();
        }
        return Mono.fromCallable(() -> {
            var authenticated = auth.resolve(new A2aAuthRequest(exchange.getRequest().getHeaders().toSingleValueMap(), Map.of(), Map.of()));
            return identities.findActiveById(authenticated.getUserId())
                    .orElseThrow(() -> new A2aAuthException(403, "USER_NOT_PROVISIONED"));
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(user -> chain.filter(exchange.mutate()
                .request(request -> request.headers(headers -> headers.set("X-Qiqi-User", user.username()))).build()))
          .onErrorResume(A2aAuthException.class, error -> {
              exchange.getResponse().setStatusCode(HttpStatusCode.valueOf(error.getHttpStatus()));
              return exchange.getResponse().setComplete();
          });
    }
}
