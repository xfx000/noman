package dev.qiqi.dataagent.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class QiqiA2aFileBridgeTest {
    private final ObjectMapper json = new ObjectMapper();
    private ObjectNode request() throws Exception {
        return (ObjectNode) json.readTree("""
                {"jsonrpc":"2.0","id":"r1","method":"SendStreamingMessage","params":{
                  "metadata":{"_agentscope_next_resume_token":"keep-me","_qiqi_inline_files":["spoof"]},
                  "message":{"role":"ROLE_USER","messageId":"m1","parts":[{"text":"analyze"}]}}}
                """);
    }
    private ObjectNode file(ObjectNode request) {
        return ((ArrayNode) request.path("params").path("message").path("parts")).addObject()
                .put("filename", "data.csv").put("mediaType", "text/csv").put("raw", "eAoxCg==");
    }
    @Test void ignoresCallerEnvelopeAndPreservesResumeToken() throws Exception {
        var request = request();
        ((ObjectNode) request.path("params").path("message")).putObject("metadata").putArray("_qiqi_inline_files").add("message-spoof");
        var normalized = json.readTree(QiqiA2aFileBridge.normalize(request.toString()));
        assertThat(normalized.path("params").path("metadata").has("_qiqi_inline_files")).isFalse();
        assertThat(normalized.path("params").path("message").path("metadata").has("_qiqi_inline_files")).isFalse();
        assertThat(normalized.path("params").path("metadata").path("_agentscope_next_resume_token").asText()).isEqualTo("keep-me");
    }
    @Test void bytesAreMovedOutOfTaskHistoryAndNeverConvertedIntoText() throws Exception {
        var request = request(); file(request);
        var result = json.readTree(QiqiA2aFileBridge.normalize(request.toString()));
        assertThat(result.path("params").path("message").toString()).doesNotContain("eAoxCg==", "\"raw\"", "spoof");
        assertThat(result.path("params").path("metadata").path("_qiqi_inline_files").get(0).path("raw").asText()).isEqualTo("eAoxCg==");
    }
    @Test void remoteUrlsAndUnsupportedFilesAreNotSilentlyIgnored() throws Exception {
        var request = request();
        var file = file(request);
        file.remove("raw"); file.put("url", "http://169.254.169.254/");
        assertThatThrownBy(() -> QiqiA2aFileBridge.normalize(request.toString())).isInstanceOf(ResponseStatusException.class);
        file.remove("url"); file.put("raw", "eAoxCg==").put("mediaType", "application/pdf");
        assertThatThrownBy(() -> QiqiA2aFileBridge.normalize(request.toString())).isInstanceOf(ResponseStatusException.class);
    }
    @Test void batchAndResumeLimitsApplyBeforeSdkAdmission() throws Exception {
        var request = request(); file(request); file(request); file(request);
        assertThatThrownBy(() -> QiqiA2aFileBridge.normalize(request.toString())).isInstanceOf(ResponseStatusException.class);
        var resume = request(); file(resume);
        ((ObjectNode) resume.path("params").path("message")).putObject("metadata").put("_agentscope_hitl_operation", "resume");
        assertThatThrownBy(() -> QiqiA2aFileBridge.normalize(resume.toString())).isInstanceOf(ResponseStatusException.class);
    }
    @Test void invalidJsonIsLeftToSdkProtocolValidation() {
        assertThat(QiqiA2aFileBridge.normalize("bad-json")).isEqualTo("bad-json");
    }
}
