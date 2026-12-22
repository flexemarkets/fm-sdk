package fm.model;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A replication package a paper cites, and every release's verdict on it: the
 * page a paper's QR code opens ({@code /r/<slug>}) reads this. Public: read it
 * with no account.
 *
 * <p>Each fm-server release replays every package it carries before it is
 * released, so the newest verdict is the release the server runs, and a miss
 * can only be an older release's.
 *
 * @param slug       the name in its page's address
 * @param title      what the page calls it
 * @param summary    the study, and what its rounds show; null when not given
 * @param paper      the paper's citation; null when not given
 * @param paperUrl   the paper's address, null until it has one
 * @param archiveDoi the DOI of the archived copy, null until it has one
 * @param file       the package itself ({@code package} on the wire)
 * @param verdicts   each release's verdict, newest first
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReplicationPackage(
    String slug,
    String title,
    String summary,
    String paper,
    String paperUrl,
    String archiveDoi,
    @JsonProperty("package") ReplicationFile file,
    List<ReplicationVerdict> verdicts) {

    /** Never null: no verdict yet reads as an empty list. */
    public ReplicationPackage {
        verdicts = verdicts == null ? List.of() : List.copyOf(verdicts);
    }
}
