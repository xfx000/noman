package dev.qiqi.dataagent.web;

import dev.qiqi.dataagent.identity.IdentityService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Demo headers cannot select persisted external identities when A2A is disabled. */
@Component
@Order(-100)
@ConditionalOnProperty(name = "qiqi.a2a.enabled", havingValue = "false", matchIfMissing = true)
final class QiqiDemoIdentityFilter implements WebFilter {
    private final IdentityService identities;
    QiqiDemoIdentityFilter(IdentityService identities) { this.identities = identities; }

    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!path.equals("/api") && !path.startsWith("/api/")) return chain.filter(exchange);
        var values = exchange.getRequest().getHeaders().get("X-Qiqi-User");
        // Preserve public metadata and existing settings/controller validation without a header.
        if (values == null) return chain.filter(exchange);
        if (values.size() != 1 || values.getFirst().isBlank()) return forbidden(exchange);
        String username = values.getFirst();
        return Mono.fromCallable(() -> identities.listDemoUsers().stream()
                        .anyMatch(user -> user.username().equals(username)))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(allowed -> allowed ? chain.filter(exchange) : forbidden(exchange));
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
    }
}
