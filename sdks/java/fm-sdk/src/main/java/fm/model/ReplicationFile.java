package fm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A replication package's zip: what it is and where it came from.
 *
 * @param sha256       the zip's SHA-256, the same as its archived copy's
 * @param bytes        its size
 * @param format       its format, e.g. {@code fm-replication-package/2}
 * @param rounds       the rounds it holds
 * @param participants the participants trading in them; null when not recorded
 * @param recordedOn   the release its rounds were recorded on; null when not recorded
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReplicationFile(
    String sha256,
    long bytes,
    String format,
    int rounds,
    Integer participants,
    ReplicationRelease recordedOn) {
}
