package dev.qiqi.dataagent.a2a;

import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.common.utils.JacksonUtils;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/** SDK 2.0.1 loses the legacy HTTP security discriminator during Nacos conversion. */
final class QiqiA2aNacosCardAdapter {
    static AiService wrap(AiService delegate) {
        // Keep the company SDK's registration, endpoint lifecycle and exception semantics.
        // A narrow decorator avoids reimplementing the unrelated MCP/skill/prompt methods.
        return (AiService) Proxy.newProxyInstance(AiService.class.getClassLoader(), new Class<?>[]{AiService.class},
                (proxy, method, args) -> {
                    Object[] forwarded = args;
                    if (method.getName().equals("releaseAgentCard") && args != null && args.length > 0
                            && args[0] instanceof AgentCard card) {
                        forwarded = args.clone();
                        forwarded[0] = publicationCopy(card);
                    }
                    try { return method.invoke(delegate, forwarded); }
                    catch (InvocationTargetException error) { throw error.getCause(); }
                });
    }

    private static AgentCard publicationCopy(AgentCard card) {
        AgentCard copy = JacksonUtils.toObj(JacksonUtils.toJson(card), AgentCard.class);
        if (copy.getSecuritySchemes() != null) {
            var wat = copy.getSecuritySchemes().get("wat");
            if (wat != null && !wat.containsKey("type") && "bearer".equals(wat.get("scheme"))
                    && "WAT".equals(wat.get("bearerFormat"))) wat.put("type", "http");
        }
        return copy;
    }
}
