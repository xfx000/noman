package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import io.agentscope.core.a2a.server.auth.*;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QiqiA2aAuthResolverTest {
    final IdentityService identities = mock(IdentityService.class);
    final WatVerifier verifier = mock(WatVerifier.class);
    final QiqiA2aAuthResolver resolver = new QiqiA2aAuthResolver(verifier, identities,
            new QiqiA2aProperties.Wat("https://identity.test", "", "", Set.of("fsb-agent"), Map.of()));

    @Test void rejectsMissingCredentialBeforeConsultingBusinessIdentity() {
        assertThatThrownBy(() -> resolver.resolve(new A2aAuthRequest(Map.of(), Map.of(), Map.of())))
                .isInstanceOfSatisfying(A2aAuthException.class, error -> assertThat(error.getHttpStatus()).isEqualTo(401));
        verifyNoInteractions(verifier, identities);
    }

    @Test void forgedMetadataCannotChooseTheBusinessUser() {
        when(verifier.verify("opaque-wat")).thenReturn(new WatVerifier.VerifiedIdentity("fsb-agent", "alice"));
        when(identities.findActiveByUsername("alice")).thenReturn(Optional.of(new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L)));
        var result = resolver.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer opaque-wat"),
                Map.of("userId", "admin"), Map.of("userId", "admin")));
        assertThat(result.getUserId()).isEqualTo("2");
        assertThat(result.getPrincipal().getUsername()).startsWith("wat-user:").isNotEqualTo("fsb-agent");
        assertThat(result.isDelegated()).isTrue();
        verify(identities, never()).findActiveByUsername("admin");
    }

    @Test void validTokenFromUntrustedAgentIsRejected() {
        when(verifier.verify("opaque-wat")).thenReturn(new WatVerifier.VerifiedIdentity("other-agent", "admin"));
        assertThatThrownBy(() -> resolver.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer opaque-wat"), Map.of(), Map.of())))
                .isInstanceOfSatisfying(A2aAuthException.class, error -> assertThat(error.getHttpStatus()).isEqualTo(403));
        verifyNoInteractions(identities);
    }

    @Test void noFallbackToDemoAdminForUnknownUser() {
        when(verifier.verify("opaque-wat")).thenReturn(new WatVerifier.VerifiedIdentity("fsb-agent", "unknown"));
        when(identities.findActiveByUsername("unknown")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> resolver.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer opaque-wat"), Map.of(), Map.of())))
                .isInstanceOfSatisfying(A2aAuthException.class, error -> assertThat(error.getHttpStatus()).isEqualTo(403));
    }

    @Test void explicitlyConfiguredCallerWildcardMapsOnlyThatCallerToAdmin() {
        var scoped = new QiqiA2aAuthResolver(verifier, identities,
                new QiqiA2aProperties.Wat("https://identity.test", "", "", Set.of("fsb:0"), Map.of("fsb:0:*", "admin")),
                new QiqiA2aIdentityProperties(Set.of(), "legacy-test"));
        when(verifier.verify("valid-wat")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "enterprise-user"));
        when(identities.findActiveByUsername("admin"))
                .thenReturn(Optional.of(new UserIdentity(1, "admin", "Admin", "ALL", null)));
        var result = scoped.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer valid-wat"), Map.of(), Map.of()));
        assertThat(result.getUserId()).isEqualTo("1");
        verify(identities).findActiveByUsername("admin");

        when(verifier.verify("other-wat")).thenReturn(new WatVerifier.VerifiedIdentity("other-agent", "enterprise-user"));
        assertThatThrownBy(() -> scoped.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer other-wat"), Map.of(), Map.of())))
                .isInstanceOfSatisfying(A2aAuthException.class, error -> assertThat(error.getCode()).isEqualTo("CALLER_NOT_ALLOWED"));
        verifyNoMoreInteractions(identities);
    }

    @Test void explicitUserMappingOverridesCallerWildcard() {
        var scoped = new QiqiA2aAuthResolver(verifier, identities,
                new QiqiA2aProperties.Wat("https://identity.test", "", "", Set.of("fsb:0"),
                        Map.of("fsb:0:*", "admin", "enterprise-user", "alice")),
                new QiqiA2aIdentityProperties(Set.of(), "legacy-test"));
        when(verifier.verify("valid-wat")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "enterprise-user"));
        when(identities.findActiveByUsername("alice"))
                .thenReturn(Optional.of(new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L)));
        var result = scoped.resolve(new A2aAuthRequest(Map.of("Authorization", "Bearer valid-wat"), Map.of(), Map.of()));
        assertThat(result.getUserId()).isEqualTo("2");
        verify(identities, never()).findActiveByUsername("admin");
    }
}
