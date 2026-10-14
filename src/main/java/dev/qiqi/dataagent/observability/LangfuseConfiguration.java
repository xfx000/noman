package dev.qiqi.dataagent.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Opt-in OTLP/HTTP exporter, scoped to Qiqi instead of the JVM-global OpenTelemetry instance. */
@Configuration
public class LangfuseConfiguration {
    private static final Logger log = LoggerFactory.getLogger(LangfuseConfiguration.class);
    private SdkTracerProvider provider;

    @Bean
    LangfuseRunExporter langfuseRunExporter(
            @Value("${qiqi.langfuse.enabled:false}") boolean enabled,
            @Value("${qiqi.langfuse.otlp-endpoint:https://cloud.langfuse.com/api/public/otel}") String endpoint,
            @Value("${qiqi.langfuse.public-key:}") String publicKey,
            @Value("${qiqi.langfuse.secret-key:}") String secretKey,
            @Value("${qiqi.model.name:unknown}") String modelName) {
        if (!enabled) return new LangfuseRunExporter(null, modelName);
        if (publicKey.isBlank() || secretKey.isBlank()) {
            log.warn("[langfuse] enabled but project API keys are missing; export disabled");
            return new LangfuseRunExporter(null, modelName);
        }
        String tracesEndpoint = normalizeEndpoint(endpoint);
        URI uri = URI.create(tracesEndpoint);
        boolean loopback = "localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost());
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !(loopback && "http".equalsIgnoreCase(uri.getScheme())))
            throw new IllegalArgumentException("Langfuse endpoint must be HTTPS (HTTP is allowed only on loopback)");
        String token = Base64.getEncoder().encodeToString(
                (publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
        OtlpHttpSpanExporter exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(tracesEndpoint)
                .addHeader("Authorization", "Basic " + token)
                .addHeader("x-langfuse-ingestion-version", "4")
                .build();
        provider = SdkTracerProvider.builder()
                .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "qiqi-data-agent")))
                .addSpanProcessor(BatchSpanProcessor.builder(exporter).setScheduleDelay(1, TimeUnit.SECONDS).build())
                .build();
        Tracer tracer = provider.get("dev.qiqi.dataagent.langfuse");
        log.info("[langfuse] metadata-only tracing enabled endpoint={}", tracesEndpoint);
        return new LangfuseRunExporter(tracer, modelName);
    }

    static String normalizeEndpoint(String endpoint) {
        String value = endpoint == null ? "" : endpoint.trim().replaceAll("/+$", "");
        if (value.isEmpty()) throw new IllegalArgumentException("Langfuse OTLP endpoint is blank");
        if (value.endsWith("/api/public/otel")) return value + "/v1/traces";
        if (value.endsWith("/api/public/otel/v1/traces")) return value;
        throw new IllegalArgumentException("Langfuse OTLP endpoint must end in /api/public/otel[/v1/traces]");
    }

    @PreDestroy
    public void shutdown() {
        if (provider != null) provider.shutdown();
    }
}
