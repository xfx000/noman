package dev.qiqi.dataagent.identity;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Optional;

/** Persistent verified-subject registry; never stores WATs, credentials or profile claims. */
@Component
public class ExternalIdentityStore implements AutoCloseable {
    public static final long FIRST_EXTERNAL_ID = 1_000_000_000_000L;
    public static final long LAST_EXTERNAL_ID = 9_007_199_254_740_991L;
    public static final int MAX_IDENTITY_LENGTH = 512;
    // H2's IF NOT EXISTS DDL can still race across connections during first-time creation.
    // Serialize initialization in this embedded JVM; normal identity queries stay per-store.
    private static final Object SCHEMA_INITIALIZATION_LOCK = new Object();
    private final Path directory;
    private Connection connection;

    @Autowired
    public ExternalIdentityStore(
            @Value("${qiqi.identity.directory:${qiqi.storage.directory:.qiqi}/identity}") String directory) {
        this(Path.of(directory));
    }

    public ExternalIdentityStore(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    public record ExternalIdentity(long id, String identityKey, String namespace, String subject,
                                   String username, boolean active, String dataScope, Long departmentId) {
        public UserIdentity identity() {
            return new UserIdentity(id, username, "External " + username, dataScope, departmentId);
        }
    }

    public synchronized ExternalIdentity findOrCreate(String namespace, String subject) {
        String key = identityKey(namespace, subject);
        Optional<ExternalIdentity> existing = findByKey(key);
        if (existing.isPresent()) return requireSubject(existing.get(), namespace, subject);
        try {
            long id;
            try (var statement = connection().createStatement();
                 var rows = statement.executeQuery("SELECT NEXT VALUE FOR external_user_id")) {
                if (!rows.next()) throw unavailable();
                id = rows.getLong(1);
            }
            if (!isExternalId(id)) throw unavailable();
            try (var statement = connection().prepareStatement("""
                    INSERT INTO external_identity
                    (identity_key, namespace, subject, local_user_id, username, active, data_scope, department_id)
                    VALUES (?, ?, ?, ?, ?, TRUE, 'ALL', NULL)
                    """)) {
                statement.setString(1, key);
                statement.setString(2, namespace);
                statement.setString(3, subject);
                statement.setLong(4, id);
                statement.setString(5, usernameFor(id));
                statement.executeUpdate();
            }
        } catch (SQLException failure) {
            // A concurrent registry instance may have inserted this exact identity first.
            if (!"23505".equals(failure.getSQLState())) throw unavailable();
        }
        return requireSubject(findByKey(key).orElseThrow(ExternalIdentityStore::unavailable), namespace, subject);
    }

    public synchronized Optional<ExternalIdentity> find(String namespace, String subject) {
        return findByKey(identityKey(namespace, subject))
                .map(record -> requireSubject(record, namespace, subject));
    }

    public synchronized Optional<ExternalIdentity> findById(long id) {
        if (!isExternalId(id)) return Optional.empty();
        return query("local_user_id = ?", id);
    }

    public synchronized Optional<ExternalIdentity> findByUsername(String username) {
        if (username == null || !username.startsWith("ext_") || username.length() > 50) return Optional.empty();
        return query("username = ?", username);
    }

    /** Internal administrative API only. Unknown identities are not created. */
    public synchronized Optional<ExternalIdentity> updateAccess(String namespace, String subject,
                                                                 boolean active, String scope, Long departmentId) {
        validateAccess(scope, departmentId);
        String key = identityKey(namespace, subject);
        var existing = findByKey(key);
        if (existing.isEmpty()) return Optional.empty();
        requireSubject(existing.get(), namespace, subject);
        try (var statement = connection().prepareStatement("""
                UPDATE external_identity SET active = ?, data_scope = ?, department_id = ? WHERE identity_key = ?
                """)) {
            statement.setBoolean(1, active);
            statement.setString(2, scope);
            statement.setObject(3, departmentId);
            statement.setString(4, key);
            if (statement.executeUpdate() != 1) throw unavailable();
        } catch (SQLException failure) {
            throw unavailable();
        }
        return findByKey(key);
    }

    public static boolean isExternalId(long id) {
        return id >= FIRST_EXTERNAL_ID && id <= LAST_EXTERNAL_ID;
    }

    public static void validateAccess(String scope, Long departmentId) {
        if (!("ALL".equals(scope) && departmentId == null)
                && !("DEPARTMENT".equals(scope) && departmentId != null && departmentId > 0)) {
            throw new IllegalArgumentException("external_identity_invalid_scope");
        }
    }

    private Optional<ExternalIdentity> findByKey(String key) {
        return query("identity_key = ?", key);
    }

    private Optional<ExternalIdentity> query(String predicate, Object value) {
        try (PreparedStatement statement = connection().prepareStatement(
                "SELECT identity_key, namespace, subject, local_user_id, username, active, data_scope, department_id "
                        + "FROM external_identity WHERE " + predicate)) {
            statement.setObject(1, value);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                var result = read(rows);
                if (rows.next()) throw unavailable();
                return Optional.of(result);
            }
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    private ExternalIdentity read(ResultSet rows) throws SQLException {
        var record = new ExternalIdentity(rows.getLong("local_user_id"), rows.getString("identity_key"),
                rows.getString("namespace"), rows.getString("subject"), rows.getString("username"),
                rows.getBoolean("active"), rows.getString("data_scope"), (Long) rows.getObject("department_id"));
        if (!isExternalId(record.id()) || !usernameFor(record.id()).equals(record.username())
                || !identityKey(record.namespace(), record.subject()).equals(record.identityKey())) throw unavailable();
        validateAccess(record.dataScope(), record.departmentId());
        return record;
    }

    private Connection connection() {
        if (connection != null) return connection;
        synchronized (SCHEMA_INITIALIZATION_LOCK) {
            return initializeConnection();
        }
    }

    private Connection initializeConnection() {
        String file = directory.resolve("external-identities").toString();
        if (file.indexOf(';') >= 0 || file.chars().anyMatch(Character::isISOControl)) throw unavailable();
        Connection opened = null;
        try {
            Files.createDirectories(directory);
            opened = DriverManager.getConnection("jdbc:h2:file:" + file + ";DB_CLOSE_ON_EXIT=FALSE;LOCK_TIMEOUT=10000", "sa", "");
            try (var statement = opened.createStatement()) {
                statement.execute("CREATE SEQUENCE IF NOT EXISTS external_user_id START WITH "
                        + FIRST_EXTERNAL_ID + " MAXVALUE " + LAST_EXTERNAL_ID + " NO CYCLE");
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS external_identity (
                            identity_key VARCHAR(64) PRIMARY KEY,
                            namespace VARCHAR(512) NOT NULL,
                            subject VARCHAR(512) NOT NULL,
                            local_user_id BIGINT NOT NULL UNIQUE,
                            username VARCHAR(50) NOT NULL UNIQUE,
                            active BOOLEAN NOT NULL,
                            data_scope VARCHAR(20) NOT NULL,
                            department_id BIGINT,
                            UNIQUE (namespace, subject),
                            CHECK ((data_scope = 'ALL' AND department_id IS NULL)
                                OR (data_scope = 'DEPARTMENT' AND department_id IS NOT NULL AND department_id > 0))
                        )
                        """);
            }
            connection = opened;
            return connection;
        } catch (Exception failure) {
            if (opened != null) try { opened.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private static String usernameFor(long id) { return "ext_" + Long.toString(id, 36); }

    private static ExternalIdentity requireSubject(ExternalIdentity record, String namespace, String subject) {
        if (!namespace.equals(record.namespace()) || !subject.equals(record.subject())) throw unavailable();
        return record;
    }

    private static String identityKey(String namespace, String subject) {
        validateIdentityPart(namespace);
        validateIdentityPart(subject);
        byte[] namespaceBytes = namespace.getBytes(StandardCharsets.UTF_8);
        byte[] subjectBytes = subject.getBytes(StandardCharsets.UTF_8);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(4).putInt(namespaceBytes.length).array());
            digest.update(namespaceBytes);
            digest.update(ByteBuffer.allocate(4).putInt(subjectBytes.length).array());
            digest.update(subjectBytes);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw unavailable(); }
    }

    private static void validateIdentityPart(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_IDENTITY_LENGTH) {
            throw new IllegalArgumentException("external_identity_invalid_subject");
        }
        // Reject malformed Unicode instead of hashing replacement characters into the same identity.
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (Character.isHighSurrogate(character)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new IllegalArgumentException("external_identity_invalid_subject");
                }
            } else if (Character.isLowSurrogate(character)) {
                throw new IllegalArgumentException("external_identity_invalid_subject");
            }
        }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("external_identity_store_unavailable");
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        if (connection == null) return;
        try { connection.close(); } catch (SQLException ignored) { }
        finally { connection = null; }
    }
}
