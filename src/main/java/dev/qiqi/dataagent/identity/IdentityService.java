package dev.qiqi.dataagent.identity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class IdentityService {
    private final JdbcTemplate jdbc;
    private final ExternalIdentityStore externalIdentities;
    private final TransactionTemplate transactions;
    private boolean mirrorTableInitialized;

    public IdentityService(JdbcTemplate jdbc) {
        this(jdbc, new ExternalIdentityStore(Path.of(".qiqi", "identity")));
    }

    @Autowired
    public IdentityService(JdbcTemplate jdbc, ExternalIdentityStore externalIdentities) {
        this.jdbc = jdbc;
        this.externalIdentities = externalIdentities;
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(
                Objects.requireNonNull(jdbc.getDataSource(), "identity_data_source_required")));
    }

    public synchronized Optional<UserIdentity> findActiveByUsername(String username) {
        if (username == null || username.isBlank()) return Optional.empty();
        if (username.trim().startsWith("ext_")) {
            try {
                return externalIdentities.findByUsername(username.trim()).flatMap(this::activeExternal);
            } catch (IllegalArgumentException | IllegalStateException | DataAccessException failure) {
                return Optional.empty();
            }
        }
        List<UserIdentity> users = jdbc.query("""
                        SELECT id, username, display_name, data_scope, department_id
                        FROM app_user WHERE username = ? AND active = TRUE
                        """, (rs, row) -> new UserIdentity(
                        rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("data_scope"), (Long) rs.getObject("department_id")), username.trim());
        return users.stream().filter(user -> user.id() < ExternalIdentityStore.FIRST_EXTERNAL_ID).findFirst();
    }

    public synchronized Optional<UserIdentity> findActiveById(String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        try {
            long numericId = Long.parseLong(id);
            if (numericId >= ExternalIdentityStore.FIRST_EXTERNAL_ID) {
                return externalIdentities.findById(numericId).flatMap(this::activeExternal);
            }
            List<UserIdentity> users = jdbc.query("""
                            SELECT id, username, display_name, data_scope, department_id
                            FROM app_user WHERE id = ? AND active = TRUE
                            """, (rs, row) -> new UserIdentity(
                            rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("data_scope"), (Long) rs.getObject("department_id")), numericId);
            return users.stream().filter(user -> !user.username().startsWith("ext_")).findFirst();
        } catch (IllegalArgumentException | IllegalStateException | DataAccessException ignored) {
            return Optional.empty();
        }
    }

    /** Invoke only after the caller namespace and the exact subject have been verified. */
    public synchronized Optional<UserIdentity> provisionExternalUser(String namespace, String subject) {
        try {
            return activeExternal(externalIdentities.findOrCreate(namespace, subject));
        } catch (RuntimeException failure) {
            // Do not expose raw subjects, SQL details, registry paths or credentials in auth failures.
            throw new IllegalStateException("external_identity_unavailable");
        }
    }

    /** Internal administration, intentionally not exposed by an HTTP controller. */
    public synchronized boolean updateExternalAccess(String namespace, String subject, boolean active,
                                                     String scope, Long departmentId) {
        try {
            var updated = externalIdentities.updateAccess(namespace, subject, active, scope, departmentId);
            if (updated.isEmpty()) return false;
            initializeMirrorTable();
            transactions.executeWithoutResult(status -> synchronizeMirror(updated.get(), false));
            return true;
        } catch (IllegalArgumentException | IllegalStateException | DataAccessException failure) {
            return false;
        }
    }

    private Optional<UserIdentity> activeExternal(ExternalIdentityStore.ExternalIdentity record) {
        if (!record.active()) return Optional.empty();
        initializeMirrorTable();
        var effective = transactions.execute(status -> synchronizeMirror(record, true));
        return effective != null && effective.active() ? Optional.of(effective.identity()) : Optional.empty();
    }

    private ExternalIdentityStore.ExternalIdentity synchronizeMirror(
            ExternalIdentityStore.ExternalIdentity record, boolean inheritRestrictions) {
        var markers = jdbc.query("""
                SELECT local_user_id, username, identity_key FROM qiqi_external_user_mirror
                WHERE local_user_id = ? OR username = ? OR identity_key = ?
                """, (rs, row) -> new MirrorMarker(rs.getLong("local_user_id"), rs.getString("username"),
                rs.getString("identity_key")), record.id(), record.username(), record.identityKey());
        if (markers.size() > 1 || (!markers.isEmpty() && !markers.getFirst().matches(record))) throw collision();
        // Keep an administrator's concurrent disable/restriction from being overwritten by
        // this transaction's older snapshot. The lock is held through the mirror update.
        var mirrors = jdbc.query("""
                SELECT id, username, data_scope, department_id, active FROM app_user WHERE id = ? OR username = ?
                FOR UPDATE
                """, (rs, row) -> new Mirror(rs.getLong("id"), rs.getString("username"),
                rs.getString("data_scope"), (Long) rs.getObject("department_id"), rs.getBoolean("active")),
                record.id(), record.username());
        if (mirrors.size() > 1) throw collision();
        if (!mirrors.isEmpty()) {
            var mirror = mirrors.getFirst();
            // A coincidentally matching app_user row without an ownership marker is still a local account.
            if (markers.isEmpty() || mirror.id() != record.id() || !mirror.username().equals(record.username())) throw collision();
            ExternalIdentityStore.validateAccess(mirror.scope(), mirror.departmentId());
            if (inheritRestrictions) record = inheritRestrictions(record, mirror);
            jdbc.update("""
                    UPDATE app_user SET display_name = ?, data_scope = ?, department_id = ?, active = ?
                    WHERE id = ? AND username = ?
                    """, record.identity().displayName(), record.dataScope(), record.departmentId(),
                    record.active(), record.id(), record.username());
        } else {
            jdbc.update("""
                    INSERT INTO app_user (id, username, display_name, data_scope, department_id, active)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, record.id(), record.username(), record.identity().displayName(), record.dataScope(),
                    record.departmentId(), record.active());
            if (markers.isEmpty()) {
                jdbc.update("""
                        INSERT INTO qiqi_external_user_mirror (local_user_id, username, identity_key) VALUES (?, ?, ?)
                        """, record.id(), record.username(), record.identityKey());
            }
        }
        return record;
    }

    private ExternalIdentityStore.ExternalIdentity inheritRestrictions(
            ExternalIdentityStore.ExternalIdentity record, Mirror mirror) {
        boolean active = record.active() && mirror.active();
        String scope = record.dataScope();
        Long departmentId = record.departmentId();
        if ("DEPARTMENT".equals(mirror.scope())) {
            if ("DEPARTMENT".equals(scope) && !Objects.equals(departmentId, mirror.departmentId())) {
                // Neither department is a subset of the other. Persist the denial so a business
                // database restart cannot erase it and silently restore access to either side.
                externalIdentities.updateAccess(record.namespace(), record.subject(), false, scope, departmentId)
                        .orElseThrow(IdentityService::collision);
                throw new IllegalStateException("external_identity_scope_conflict");
            }
            scope = "DEPARTMENT";
            departmentId = mirror.departmentId();
        }
        if (active != record.active() || !scope.equals(record.dataScope())
                || !Objects.equals(departmentId, record.departmentId())) {
            return externalIdentities.updateAccess(record.namespace(), record.subject(), active, scope, departmentId)
                    .orElseThrow(IdentityService::collision);
        }
        return record;
    }

    private void initializeMirrorTable() {
        if (mirrorTableInitialized) return;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qiqi_external_user_mirror (
                    local_user_id BIGINT PRIMARY KEY,
                    username VARCHAR(50) NOT NULL UNIQUE,
                    identity_key VARCHAR(64) NOT NULL UNIQUE
                )
                """);
        mirrorTableInitialized = true;
    }

    private static IllegalStateException collision() {
        return new IllegalStateException("external_identity_mirror_conflict");
    }

    private record Mirror(long id, String username, String scope, Long departmentId, boolean active) { }
    private record MirrorMarker(long id, String username, String identityKey) {
        boolean matches(ExternalIdentityStore.ExternalIdentity record) {
            return id == record.id() && username.equals(record.username()) && identityKey.equals(record.identityKey());
        }
    }

    public List<UserIdentity> listDemoUsers() {
        return jdbc.query("""
                SELECT id, username, display_name, data_scope, department_id
                FROM app_user WHERE active = TRUE AND
                    ((id = 1 AND username = 'admin') OR (id = 2 AND username = 'alice') OR (id = 3 AND username = 'bob'))
                ORDER BY id
                """, (rs, row) -> new UserIdentity(
                rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                rs.getString("data_scope"), (Long) rs.getObject("department_id")));
    }
}
