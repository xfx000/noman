package dev.qiqi.dataagent.web;

import dev.qiqi.dataagent.agent.CreativeFeature;
import dev.qiqi.dataagent.agent.DataAgentService;
import dev.qiqi.dataagent.agent.RunCoordinator;
import dev.qiqi.dataagent.chart.ChartProperties;
import dev.qiqi.dataagent.identity.IdentityService;
import dev.qiqi.dataagent.identity.UserIdentity;
import dev.qiqi.dataagent.network.WebSearchProperties;
import dev.qiqi.dataagent.observability.RunTraceStore;
import dev.qiqi.dataagent.plan.AnalysisPlanGate;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ChatMetadataTest {
    private ChatController controller(IdentityService identities, boolean a2aEnabled) {
        return new ChatController(mock(DataAgentService.class), mock(CreativeFeature.class), identities,
                mock(AgentEventMapper.class), new ChartProperties(false, URI.create("http://localhost:3033/mcp"), Duration.ofSeconds(30)),
                new WebSearchProperties(false, "", Duration.ofSeconds(15)), mock(RunTraceStore.class),
                mock(RunCoordinator.class), mock(AnalysisPlanGate.class), Duration.ofMinutes(10), a2aEnabled);
    }

    @Test void nonA2aMetadataKeepsDemoUsersWithoutRequiringAnIdentityHeader() {
        var identities = mock(IdentityService.class);
        when(identities.listDemoUsers()).thenReturn(List.of(
                new UserIdentity(1, "admin", "Admin", "ALL", null),
                new UserIdentity(2, "alice", "Alice", "DEPARTMENT", 10L),
                new UserIdentity(3, "bob", "Bob", "DEPARTMENT", 20L)));

        var metadata = controller(identities, false).meta(null);

        assertThat(metadata.get("demoUserSelectionEnabled")).isEqualTo(true);
        assertThat(metadata).doesNotContainKey("currentUser");
        assertThat((List<?>) metadata.get("demoUsers")).hasSize(3);
        verify(identities).listDemoUsers();
        verifyNoMoreInteractions(identities);
    }

    @Test void a2aMetadataContainsOnlyTheCurrentIdentityWithoutEnumeratingUsers() {
        var identities = mock(IdentityService.class);
        when(identities.findActiveByUsername("fsb_test_one")).thenReturn(Optional.of(
                new UserIdentity(101, "fsb_test_one", "FSB Test One", "ALL", null)));

        var metadata = controller(identities, true).meta("fsb_test_one");
        var currentUser = Map.of("username", "fsb_test_one", "displayName", "FSB Test One",
                "dataScope", "ALL", "departmentId", "");

        assertThat(metadata.get("currentUser")).isEqualTo(currentUser);
        assertThat(metadata.get("demoUsers")).isEqualTo(List.of(currentUser));
        assertThat(metadata.get("demoUserSelectionEnabled")).isEqualTo(false);
        verify(identities).findActiveByUsername("fsb_test_one");
        verifyNoMoreInteractions(identities);
    }

    @Test void a2aMetadataDoesNotFallBackToDemoUsersForMissingIdentity() {
        var identities = mock(IdentityService.class);
        when(identities.findActiveByUsername(null)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> controller(identities, true).meta(null))
                .isInstanceOf(SecurityException.class);

        verify(identities).findActiveByUsername(null);
        verifyNoMoreInteractions(identities);
    }

    @Test void a2aMetadataDoesNotFallBackToDemoUsersForUnknownOrInactiveIdentity() {
        var identities = mock(IdentityService.class);
        when(identities.findActiveByUsername("inactive")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> controller(identities, true).meta("inactive"))
                .isInstanceOf(SecurityException.class);

        verify(identities).findActiveByUsername("inactive");
        verifyNoMoreInteractions(identities);
    }
}
