package dev.qiqi.dataagent.a2a;

/** Only the identity service may assert the business user or calling agent. */
public interface WatVerifier {
    VerifiedIdentity verify(String token);
    record VerifiedIdentity(String agentId, String userId) {}
}
