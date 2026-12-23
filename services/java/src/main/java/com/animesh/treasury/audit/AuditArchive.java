// Author: Animesh Kumar Dubey
package com.animesh.treasury.audit;

import com.animesh.treasury.audit.AuditTrail.Entry;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.outbox.Outbox;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;
import tools.jackson.databind.ObjectMapper;

/**
 * Copies new audit entries to object storage with a lock, so that nobody can change or delete the
 * file before its time is over, not even an administrator. Off when no bucket is set.
 */
@Component
public class AuditArchive implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AuditArchive.class);
    private static final int PER_FILE = 5000;
    private final AuditTrail trail;
    private final JdbcClient sql;
    private final ObjectMapper json;
    private final TreasuryProperties.Audit settings;
    private final Clock clock;
    private final S3Client storage;

    public record Archived(String tenant, long fromSeq, long toSeq, String objectKey, String sha256, Instant archivedAt) {
    }

    @Autowired
    public AuditArchive(AuditTrail trail, JdbcClient sql, ObjectMapper json, TreasuryProperties properties, Clock clock) {
        this.trail = trail;
        this.sql = sql;
        this.json = json;
        this.settings = properties.audit();
        this.clock = clock;
        this.storage = settings.archiveEnabled() ? client(settings) : null;
    }

    private static S3Client client(TreasuryProperties.Audit settings) {
        S3ClientBuilder builder = S3Client.builder().region(Region.of(settings.region()))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).forcePathStyle(settings.pathStyle());
        if (!settings.endpoint().isBlank()) {
            builder.endpointOverride(URI.create(settings.endpoint()));
        }
        return builder.build();
    }

    /** Writes everything that is not archived yet. Returns the number of entries. */
    public int archive() {
        if (storage == null) {
            return 0;
        }
        int written = 0;
        for (String tenant : trail.tenants()) {
            List<Entry> page = trail.after(tenant, lastOf(tenant), PER_FILE);
            while (!page.isEmpty()) {
                write(tenant, page);
                written += page.size();
                page = trail.after(tenant, page.getLast().seq(), PER_FILE);
            }
        }
        return written;
    }

    /** Seconds since the oldest entry that is in no file yet; 0 when there is none, or nothing is archived here. */
    public long oldestWaiting() {
        return storage == null ? 0 : sql.sql("SELECT coalesce(extract(epoch FROM ?::timestamptz - min(at)), 0)::bigint "
                + "FROM audit_entry e WHERE seq > (SELECT coalesce(max(to_seq), 0) FROM audit_archive WHERE tenant = e.tenant)")
                .param(Outbox.utc(clock.instant())).query(Long.class).single();
    }

    private long lastOf(String tenant) {
        return sql.sql("SELECT coalesce(max(to_seq), 0) FROM audit_archive WHERE tenant = ?").param(tenant)
                .query(Long.class).single();
    }

    /** The file name comes from the entries, so a second try after a stop writes the same file. */
    private void write(String tenant, List<Entry> entries) {
        String body = entries.stream().map(json::writeValueAsString).collect(Collectors.joining("\n", "", "\n"));
        String key = "audit/%s/%012d-%012d.ndjson".formatted(tenant, entries.getFirst().seq(), entries.getLast().seq());
        Instant now = clock.instant();
        storage.putObject(put -> put.bucket(settings.bucket()).key(key).contentType("application/x-ndjson")
                .objectLockMode(ObjectLockMode.COMPLIANCE).objectLockRetainUntilDate(now.plus(settings.keepFor())),
                RequestBody.fromString(body));
        sql.sql("INSERT INTO audit_archive (tenant, from_seq, to_seq, object_key, sha256, archived_at) "
                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(tenant, entries.getFirst().seq(), entries.getLast().seq(), key, AuditTrail.sha256(body),
                        Outbox.utc(now)).update();
        LOG.info("Archived {} audit entries as {}", entries.size(), key);
    }

    public List<Archived> files(String tenant) {
        return sql.sql("SELECT * FROM audit_archive WHERE tenant = ? ORDER BY to_seq DESC LIMIT 100").param(tenant)
                .query(Archived.class).list();
    }

    @Override
    public void close() {
        if (storage != null) {
            storage.close();
        }
    }
}
