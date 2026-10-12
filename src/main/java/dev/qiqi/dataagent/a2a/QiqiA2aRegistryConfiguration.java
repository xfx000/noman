package dev.qiqi.dataagent.a2a;

import com.alibaba.nacos.api.ai.AiFactory;
import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.exception.NacosException;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.nacos.a2a.registry.*;
import java.util.Properties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.*;

/** Registration is opt-in; local tests never write to the company Registry. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"qiqi.a2a.enabled", "qiqi.a2a.nacos.enabled"}, havingValue = "true")
class QiqiA2aRegistryConfiguration {
    @Bean(destroyMethod = "shutdown") AiService qiqiAiService(QiqiA2aProperties config) throws NacosException {
        var nacos = config.nacos();
        if (blank(nacos.serverAddr()) || blank(nacos.identityId()) || blank(nacos.identitySecret()))
            throw new IllegalArgumentException("Nacos registration requires server address and Agent identity credentials");
        Properties properties = new Properties();
        properties.setProperty("serverAddr", nacos.serverAddr());
        properties.setProperty("namespace", "public");
        properties.setProperty("username", nacos.identityId());
        properties.setProperty("password", nacos.identitySecret());
        // The company Nacos AI gRPC service can commit a Card after the SDK's 3 s default expires.
        // Wait for its acknowledgement before proceeding to dynamic Endpoint registration.
        properties.setProperty("nacosAiRequestTimeout", "15000");
        return AiFactory.createAiService(properties);
    }
    @Bean NacosAgentRegistry qiqiAgentRegistry(AiService qiqiAiService) {
        return NacosAgentRegistry.builder(QiqiA2aNacosCardAdapter.wrap(qiqiAiService)).nacosA2aProperties(NacosA2aRegistryProperties.builder()
                .setAsLatest(true).enabledRegisterEndpoint(true).overwritePreferredTransport("JSONRPC").build()).build();
    }
    @Bean ApplicationListener<ApplicationReadyEvent> qiqiRegisterWhenReady(AgentScopeA2aServer server) {
        return event -> server.postEndpointReady();
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
