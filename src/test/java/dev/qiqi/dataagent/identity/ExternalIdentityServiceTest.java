package dev.qiqi.dataagent.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

class ExternalIdentityServiceTest {
    @TempDir Path directory;

    @Test
    void localDemoLookupsNeverInitializeTheExternalRegistry() {
        Path unused = directory.resolve("not-created");
        try (var store = new ExternalIdentityStore(unused)) {
            var service = new IdentityService(businessDatabase(), store);
            assertThat(service.findActiveById("1")).isPresent();
            assertThat(service.findActiveByUsername("alice")).isPresent();
            assertThat(service.listDemoUsers()).extracting(UserIdentity::username)
                    .containsExactly("admin", "alice", "bob");
            assertThat(Files.exists(unused)).isFalse();
        }
    }

    @Test
    void jitPreservesExactSubjectAndNamespaceWithoutSharingAdmin() {
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(businessDatabase(), store);
            var first = service.provisionExternalUser("fsb-production", "Alice").orElseThrow();
            assertThat(first.id()).isGreaterThanOrEqualTo(ExternalIdentityStore.FIRST_EXTERNAL_ID);
            assertThat(first.username()).startsWith("ext_").hasSizeLessThanOrEqualTo(50);
            assertThat(first.dataScope()).isEqualTo("ALL");
            assertThat(first.departmentId()).isNull();
            assertThat(service.provisionExternalUser("fsb-production", "Alice")).contains(first);
            assertThat(service.provisionExternalUser("fsb-production", "Alice ").orElseThrow().id())
                    .isNotEqualTo(first.id());
            assertThat(service.provisionExternalUser("fsb-production", "alice").orElseThrow().id())
                    .isNotEqualTo(first.id());
            assertThat(service.provisionExternalUser("fsb-test", "Alice").orElseThrow().id())
                    .isNotEqualTo(first.id());
            assertThat(service.listDemoUsers()).hasSize(3);
        }
    }

    @Test
    void restartAndBusinessRebuildKeepIdsAndAuditForeignKeyWorks() {
        UserIdentity first;
        try (var store = new ExternalIdentityStore(directory)) {
            first = new IdentityService(businessDatabase(), store)
                    .provisionExternalUser("fsb", "user-1").orElseThrow();
        }
        JdbcTemplate rebuilt = businessDatabase();
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(rebuilt, store);
            assertThat(service.findActiveById(Long.toString(first.id()))).contains(first);
            assertThat(service.findActiveByUsername(first.username())).contains(first);
            assertThat(service.provisionExternalUser("fsb", "user-1")).contains(first);
            assertThat(service.provisionExternalUser("fsb", "user-2").orElseThrow().id())
                    .isGreaterThan(first.id());
            assertThat(rebuilt.update("""
                    INSERT INTO query_audit
                    (query_id, user_id, conversation_id, sql_text, success, duration_ms)
                    VALUES ('external-audit', ?, 'conversation', 'SELECT 1', TRUE, 1)
                    """, first.id())).isEqualTo(1);
        }
    }

    @Test
    void disabledAndDepartmentAccessPersistAndCannotBeResetByJit() {
        UserIdentity first;
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(businessDatabase(), store);
            first = service.provisionExternalUser("fsb", "limited").orElseThrow();
            assertThat(service.updateExternalAccess("fsb", "limited", true, "DEPARTMENT", 10L)).isTrue();
            var limited = service.provisionExternalUser("fsb", "limited").orElseThrow();
            assertThat(limited.id()).isEqualTo(first.id());
            assertThat(limited.dataScope()).isEqualTo("DEPARTMENT");
            assertThat(limited.departmentId()).isEqualTo(10L);
            assertThat(service.updateExternalAccess("fsb", "limited", false, "DEPARTMENT", 10L)).isTrue();
            assertThat(service.provisionExternalUser("fsb", "limited")).isEmpty();
        }
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(businessDatabase(), store);
            assertThat(service.provisionExternalUser("fsb", "limited")).isEmpty();
            assertThat(service.findActiveById(Long.toString(first.id()))).isEmpty();
            assertThat(service.findActiveByUsername(first.username())).isEmpty();
            assertThat(service.updateExternalAccess("fsb", "limited", true, "DEPARTMENT", 10L)).isTrue();
            assertThat(service.provisionExternalUser("fsb", "limited").orElseThrow().departmentId()).isEqualTo(10L);
        }
    }

    @Test
    void stricterBusinessMirrorIsInheritedAndNeverElevatedByProvisioning() {
        UserIdentity first;
        JdbcTemplate business = businessDatabase();
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(business, store);
            first = service.provisionExternalUser("fsb", "narrowed").orElseThrow();
            business.update("UPDATE app_user SET data_scope = 'DEPARTMENT', department_id = 10 WHERE id = ?", first.id());
            assertThat(service.findActiveById(Long.toString(first.id())).orElseThrow().dataScope())
                    .isEqualTo("DEPARTMENT");
            business.update("UPDATE app_user SET active = FALSE WHERE id = ?", first.id());
            assertThat(service.provisionExternalUser("fsb", "narrowed")).isEmpty();
        }
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(businessDatabase(), store);
            assertThat(service.findActiveById(Long.toString(first.id()))).isEmpty();
            assertThat(store.find("fsb", "narrowed").orElseThrow().departmentId()).isEqualTo(10L);
        }
    }

    @Test
    void registryDepartmentLimitWinsOverWidenedMirrorAndConflictingDepartmentsDeny() {
        JdbcTemplate business = businessDatabase();
        try (var store = new ExternalIdentityStore(directory)) {
            var service = new IdentityService(business, store);
            var first = service.provisionExternalUser("fsb", "department").orElseThrow();
            assertThat(service.updateExternalAccess("fsb", "department", true, "DEPARTMENT", 20L)).isTrue();
            business.update("UPDATE app_user SET data_scope = 'ALL', department_id = NULL WHERE id = ?", first.id());
            assertThat(service.findActiveByUsername(first.username()).orElseThrow().departmentId()).isEqualTo(20L);
            business.update("UPDATE app_user SET data_scope = 'DEPARTMENT', department_id = 10 WHERE id = ?", first.id());
            assertThat(service.findActiveById(Long.toString(first.id()))).isEmpty();
            assertThat(store.find("fsb", "department").orElseThrow().departmentId()).isEqualTo(20L);
            assertThat(store.find("fsb", "department").orElseThrow().active()).isFalse();
            assertThat(new IdentityService(businessDatabase(), store).provisionExternalUser("fsb", "department")).isEmpty();
        }
    }

    @Test
    void localIdAndUsernameCollisionsFailClosedWithoutOverwritingRows() {
        try (var store = new ExternalIdentityStore(directory)) {
            var record = store.findOrCreate("fsb", "collision");
            JdbcTemplate firstDatabase = businessDatabase();
            firstDatabase.update("""
                    INSERT INTO app_user (id, username, display_name, data_scope, active)
                    VALUES (?, 'existing-local', 'Local', 'ALL', TRUE)
                    """, record.id());
            assertThatThrownBy(() -> new IdentityService(firstDatabase, store).provisionExternalUser("fsb", "collision"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("external_identity_unavailable").hasNoCause();
            assertThat(firstDatabase.queryForObject("SELECT username FROM app_user WHERE id = ?", String.class, record.id()))
                    .isEqualTo("existing-local");
            JdbcTemplate secondDatabase = businessDatabase();
            secondDatabase.update("""
                    INSERT INTO app_user (id, username, display_name, data_scope, active)
                    VALUES (9, ?, 'Local', 'ALL', TRUE)
                    """, record.username());
            assertThatThrownBy(() -> new IdentityService(secondDatabase, store).provisionExternalUser("fsb", "collision"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("external_identity_unavailable").hasNoCause();
            assertThat(secondDatabase.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, record.username()))
                    .isEqualTo(9L);
        }
    }

    @RepeatedTest(5)
    void concurrentJitAcrossStoresHasOnePersistentAndOneMirroredIdentity() throws Exception {
        try (var firstStore = new ExternalIdentityStore(directory);
             var secondStore = new ExternalIdentityStore(directory);
             var executor = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<Future<Long>>();
            for (int i = 0; i < 32; i++) {
                var store = i % 2 == 0 ? firstStore : secondStore;
                futures.add(executor.submit(() -> store.findOrCreate("fsb", "same-user").id()));
            }
            var ids = new HashSet<Long>();
            for (var future : futures) ids.add(future.get());
            assertThat(ids).hasSize(1);
            JdbcTemplate business = businessDatabase();
            var service = new IdentityService(business, firstStore);
            futures.clear();
            for (int i = 0; i < 32; i++) {
                futures.add(executor.submit(() -> service.provisionExternalUser("fsb", "same-user").orElseThrow().id()));
            }
            for (var future : futures) assertThat(future.get()).isIn(ids);
            assertThat(business.queryForObject("SELECT COUNT(*) FROM app_user WHERE id >= ?", Long.class,
                    ExternalIdentityStore.FIRST_EXTERNAL_ID)).isEqualTo(1L);
        }
    }

    @Test
    void concurrentBusinessRestrictionWaitsForMirrorLockAndIsNotOverwritten() throws Exception {
        JdbcTemplate business = businessDatabase();
        try (var store = new ExternalIdentityStore(directory);
             var executor = Executors.newFixedThreadPool(2)) {
            var first = new IdentityService(business, store).provisionExternalUser("fsb", "concurrent-limit").orElseThrow();
            var mirrorRead = new CountDownLatch(1);
            var releaseJit = new CountDownLatch(1);
            var adminExecuting = new CountDownLatch(1);
            var pauseOnce = new AtomicBoolean(true);
            JdbcTemplate observed = spy(business);
            doAnswer(invocation -> {
                Object result = invocation.callRealMethod();
                String sql = invocation.getArgument(0);
                if (sql.contains("FROM app_user WHERE id = ? OR username = ?") && pauseOnce.compareAndSet(true, false)) {
                    mirrorRead.countDown();
                    assertThat(releaseJit.await(10, TimeUnit.SECONDS)).isTrue();
                }
                return result;
            }).when(observed).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
            var service = new IdentityService(observed, store);
            var jit = executor.submit(() -> service.provisionExternalUser("fsb", "concurrent-limit"));
            try {
                assertThat(mirrorRead.await(10, TimeUnit.SECONDS)).isTrue();
                var restrict = executor.submit(() -> {
                    // Explicitly use another connection, not the JIT transaction's thread-bound one.
                    try (var connection = business.getDataSource().getConnection();
                         var settings = connection.createStatement();
                         var statement = connection.prepareStatement("""
                                 UPDATE app_user SET active = FALSE, data_scope = 'DEPARTMENT', department_id = 10 WHERE id = ?
                                 """)) {
                        settings.execute("SET LOCK_TIMEOUT 10000");
                        statement.setLong(1, first.id());
                        adminExecuting.countDown();
                        return statement.executeUpdate();
                    }
                });
                assertThat(adminExecuting.await(10, TimeUnit.SECONDS)).isTrue();
                // The JIT has completed its SELECT but is deliberately paused before its UPDATE.
                // Without FOR UPDATE the administrative write finishes here and is then lost.
                assertThatThrownBy(() -> restrict.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                releaseJit.countDown();
                assertThat(jit.get(10, TimeUnit.SECONDS)).contains(first);
                assertThat(restrict.get(10, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                releaseJit.countDown();
            }
            assertThat(business.queryForObject("SELECT active FROM app_user WHERE id = ?", Boolean.class, first.id())).isFalse();
            assertThat(business.queryForObject("SELECT data_scope FROM app_user WHERE id = ?", String.class, first.id()))
                    .isEqualTo("DEPARTMENT");
            assertThat(business.queryForObject("SELECT department_id FROM app_user WHERE id = ?", Long.class, first.id())).isEqualTo(10L);
            assertThat(service.provisionExternalUser("fsb", "concurrent-limit")).isEmpty();
            var persisted = store.find("fsb", "concurrent-limit").orElseThrow();
            assertThat(persisted.active()).isFalse();
            assertThat(persisted.dataScope()).isEqualTo("DEPARTMENT");
            assertThat(persisted.departmentId()).isEqualTo(10L);
            assertThat(new IdentityService(businessDatabase(), store).provisionExternalUser("fsb", "concurrent-limit")).isEmpty();
        }
    }

    @Test
    void invalidIdentityAndScopeAreRejectedWithoutTruncationOrDiskWrites() {
        Path unused = directory.resolve("invalid-not-created");
        try (var store = new ExternalIdentityStore(unused)) {
            var service = new IdentityService(businessDatabase(), store);
            assertThatThrownBy(() -> service.provisionExternalUser(" ", "user")).hasMessage("external_identity_unavailable");
            assertThatThrownBy(() -> service.provisionExternalUser("fsb", " ")).hasMessage("external_identity_unavailable");
            assertThatThrownBy(() -> service.provisionExternalUser("fsb", "x".repeat(513))).hasMessage("external_identity_unavailable");
            assertThatThrownBy(() -> service.provisionExternalUser("x".repeat(513), "user")).hasMessage("external_identity_unavailable");
            assertThatThrownBy(() -> store.updateAccess("fsb", "user", true, "ALL", 10L))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("external_identity_invalid_scope");
            assertThatThrownBy(() -> store.updateAccess("fsb", "user", true, "DEPARTMENT", null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("external_identity_invalid_scope");
            assertThat(Files.exists(unused)).isFalse();
        }
    }

    private JdbcTemplate businessDatabase() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:external-identity-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql"), new ClassPathResource("data.sql"))
                .execute(dataSource);
        return new JdbcTemplate(dataSource);
    }
}
