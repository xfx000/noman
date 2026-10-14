package dev.qiqi.dataagent.a2a;

import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import io.agentscope.core.a2a.server.auth.*;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QiqiA2aProvisioningTest {
    private final IdentityService identities = mock(IdentityService.class);
    private final WatVerifier verifier = mock(WatVerifier.class);
    private final QiqiA2aProperties.Wat wat = new QiqiA2aProperties.Wat("https://identity.test/", "", "",
            Set.of("fsb:0"), Map.of("fsb:0:*", "admin", "person-a", "admin"));

    private QiqiA2aAuthResolver resolver(String namespace) {
        return new QiqiA2aAuthResolver(verifier, identities, wat, new QiqiA2aIdentityProperties(null, namespace));
    }

    private A2aAuthRequest request(String token) {
        return new A2aAuthRequest(Map.of("Authorization", "Bearer " + token),
                Map.of("userId", "admin", "identityNamespace", "forged", "watUserId", "person-b"),
                Map.of("userId", "1"));
    }

    @Test void verifiedFsbUsersHaveDistinctLocalIdentitiesDespiteOldAdminMappings() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(verifier.verify("b")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-b"));
        when(identities.provisionExternalUser("prod", "person-a"))
                .thenReturn(Optional.of(new UserIdentity(1000000001L, "ext_a", "A", "ALL", null)));
        when(identities.provisionExternalUser("prod", "person-b"))
                .thenReturn(Optional.of(new UserIdentity(1000000002L, "ext_b", "B", "ALL", null)));
        var resolver = resolver("prod");
        var a = resolver.resolve(request("a"));
        var b = resolver.resolve(request("b"));
        assertThat(a.getUserId()).isEqualTo("1000000001");
        assertThat(b.getUserId()).isEqualTo("1000000002");
        assertThat(a.getPrincipal().getUsername()).isNotEqualTo(b.getPrincipal().getUsername());
        assertThat(resolver.resolve(request("a")).getPrincipal().getUsername()).isEqualTo(a.getPrincipal().getUsername());
        verify(identities, never()).findActiveByUsername(anyString());
    }

    @Test void provisionedButInactiveUserDoesNotFallBackToSharedAdmin() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(identities.provisionExternalUser("prod", "person-a")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> resolver("prod").resolve(request("a")))
                .isInstanceOfSatisfying(A2aAuthException.class, e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(403);
                    assertThat(e.getCode()).isEqualTo("USER_INACTIVE");
                });
        verify(identities, never()).findActiveByUsername(anyString());
    }

    @Test void provisionedRestrictedIdentityIsUsedWithoutGrantingAllAgain() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(identities.provisionExternalUser("prod", "person-a"))
                .thenReturn(Optional.of(new UserIdentity(1000000001L, "ext_a", "A", "DEPARTMENT", 10L)));
        assertThat(resolver("prod").resolve(request("a")).getUserId()).isEqualTo("1000000001");
        verify(identities).provisionExternalUser("prod", "person-a");
        verifyNoMoreInteractions(identities);
    }

    @Test void unavailableIdentityRegistryIsNotReportedAsInactiveOrMappedToAdmin() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(identities.provisionExternalUser("prod", "person-a"))
                .thenThrow(new IllegalStateException("external_identity_unavailable"));
        assertThatThrownBy(() -> resolver("prod").resolve(request("a")))
                .isInstanceOfSatisfying(A2aAuthException.class, e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(503);
                    assertThat(e.getCode()).isEqualTo("IDENTITY_STORE_UNAVAILABLE");
                });
        verify(identities, never()).findActiveByUsername(anyString());
    }

    @Test void allowlistRunsBeforeProvisioningEvenForConfiguredFsbCaller() {
        var untrusted = new QiqiA2aAuthResolver(verifier, identities,
                new QiqiA2aProperties.Wat("https://identity.test", "", "", Set.of("another-agent"), Map.of()),
                new QiqiA2aIdentityProperties(null, "prod"));
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        assertThatThrownBy(() -> untrusted.resolve(request("a"))).isInstanceOf(A2aAuthException.class);
        verifyNoInteractions(identities);
    }

    @Test void invalidWatNeverProvisionsAnything() {
        when(verifier.verify("a")).thenThrow(new A2aAuthException(401, "WAT_INVALID"));
        assertThatThrownBy(() -> resolver("prod").resolve(request("a"))).isInstanceOf(A2aAuthException.class);
        verifyNoInteractions(identities);
    }

    @Test void blankVerifiedSubjectCannotCreateIdentity() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", " "));
        assertThatThrownBy(() -> resolver("prod").resolve(request("a"))).isInstanceOf(A2aAuthException.class);
        verifyNoInteractions(identities);
    }

    @Test void namespaceAndExactSubjectAreServerOwnedNotMessageMetadata() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", " Person-A "));
        when(identities.provisionExternalUser("wat:https://identity.test", " Person-A "))
                .thenReturn(Optional.of(new UserIdentity(1000000001L, "ext_a", "A", "ALL", null)));
        assertThat(resolver("").resolve(request("a")).getUserId()).isEqualTo("1000000001");
        verify(identities).provisionExternalUser("wat:https://identity.test", " Person-A ");
        verifyNoMoreInteractions(identities);
    }

    @Test void sameSubjectInDifferentIdentityDomainsHasDifferentPrincipal() {
        when(verifier.verify("a")).thenReturn(new WatVerifier.VerifiedIdentity("fsb:0", "person-a"));
        when(identities.provisionExternalUser(anyString(), eq("person-a")))
                .thenReturn(Optional.of(new UserIdentity(1000000001L, "ext_a", "A", "ALL", null)));
        assertThat(resolver("prod").resolve(request("a")).getPrincipal().getUsername())
                .isNotEqualTo(resolver("test").resolve(request("a")).getPrincipal().getUsername());
    }

    @Test void defaultNamespaceNormalizesTrailingSlashHostAndDefaultPort() {
        var policy = new QiqiA2aIdentityProperties(null, "");
        assertThat(policy.effectiveNamespace("https://IDENTITY.test:443/"))
                .isEqualTo(policy.effectiveNamespace("https://identity.test"));
        assertThat(policy.effectiveNamespace("http://identity.test"))
                .isNotEqualTo(policy.effectiveNamespace("https://identity.test"));
        assertThat(policy.effectiveNamespace("https://identity.test/a%2Fb"))
                .isNotEqualTo(policy.effectiveNamespace("https://identity.test/a/b"));
        assertThatThrownBy(() -> policy.effectiveNamespace("" )).isInstanceOf(IllegalArgumentException.class);
    }
}
