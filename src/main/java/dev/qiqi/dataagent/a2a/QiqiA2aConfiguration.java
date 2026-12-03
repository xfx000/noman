package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.qiqi.dataagent.agent.*;
import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.network.WebSearchProperties;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.plan.AnalysisPlanGate;
import dev.qiqi.dataagent.storage.LocalWorkspace;
import dev.qiqi.dataagent.web.AgentEventMapper;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.auth.A2aAuthResolver;
import io.agentscope.core.a2a.server.card.ConfigurableAgentCard;
import io.agentscope.core.a2a.server.hitl.HitlServerProperties;
import io.agentscope.core.a2a.server.transport.TransportProperties;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.a2aproject.sdk.spec.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({QiqiA2aProperties.class, QiqiA2aIdentityProperties.class})
@ConditionalOnProperty(name = "qiqi.a2a.enabled", havingValue = "true")
public class QiqiA2aConfiguration {
    @Bean @ConditionalOnMissingBean(WatVerifier.class)
    WatVerifier watVerifier(QiqiA2aProperties config, ObjectMapper json) {
        if (config.wat().baseUrl().isBlank() || config.wat().trustedAgentIds().isEmpty())
            throw new IllegalArgumentException("A2A requires WAT verification and an explicit caller allowlist");
        return new IdentityServiceWatVerifier(config.wat(), config.nacos(), json);
    }

    @Bean A2aAuthResolver a2aAuthResolver(WatVerifier verifier, IdentityService identities, QiqiA2aProperties config,
                                      QiqiA2aIdentityProperties provisioning) {
        return new QiqiA2aAuthResolver(verifier, identities, config.wat(), provisioning);
    }

    @Bean QiqiA2aRunner qiqiA2aRunner(DataAgentFactory factory, IdentityService identities, AnalysisPlanGate plans,
            RunCoordinator coordinator, RunTraceStore traces, AgentEventMapper mapper, CreativeFeature creative,
            WebSearchProperties webSearch, LocalWorkspace workspace,
            @Value("${qiqi.model.run-timeout:10m}") Duration timeout, dev.qiqi.dataagent.files.CsvFiles files) {
        return new QiqiA2aRunner(factory, identities, plans, coordinator, traces, mapper, creative, webSearch, workspace, timeout, files);
    }

    @Bean AgentScopeA2aServer qiqiA2aServer(QiqiA2aProperties config, QiqiA2aRunner runner, A2aAuthResolver auth,
            ObjectProvider<io.agentscope.core.nacos.a2a.registry.NacosAgentRegistry> registry) {
        URI uri = URI.create(config.publicUrl());
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !"/a2a".equals(uri.getPath()))
            throw new IllegalArgumentException("qiqi.a2a.public-url must be an absolute http(s) URL ending in /a2a");
        var card = new ConfigurableAgentCard.Builder().name(config.name()).description(runner.getAgentDescription())
                .url(uri.toString()).version("0.1.0").defaultInputModes(QiqiA2aAttachments.INPUT_MODES)
                .defaultOutputModes(List.of("text/plain", "text/markdown", "application/json", QiqiA2aA2uiBridge.MEDIA_TYPE))
                .securitySchemes(Map.of("wat", HTTPAuthSecurityScheme.builder().scheme("bearer").bearerFormat("WAT").build()))
                .security(List.of(Map.of("wat", List.of())))
                .skills(List.of(AgentSkill.builder().id("data-analysis").name("业务数据分析")
                        .description(runner.getAgentDescription()).tags(List.of("SQL", "数据分析", "图表", "证据报告"))
                        .examples(List.of("分析销售变化并生成图表报告")).build())).build();
        var builder = AgentScopeA2aServer.builder(runner).agentCard(card).authResolver(auth)
                .withTransport(TransportProperties.builder("JSONRPC").host(uri.getHost())
                        .port(uri.getPort() < 0 ? ("https".equals(uri.getScheme()) ? 443 : 80) : uri.getPort())
                        .path("/a2a").supportTls("https".equals(uri.getScheme())).build())
                .hitlServerProperties(HitlServerProperties.builder().enabled(true)
                        .durability(HitlServerProperties.Durability.LOCAL).build());
        registry.ifAvailable(builder::withAgentRegistry);
        return builder.build();
    }
}
