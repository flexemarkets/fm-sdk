package fm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What one release did with a replication package: it replayed the package on
 * the run the release was cut from, and of its rounds this many reproduced --
 * every holding, and the tape trade for trade.
 *
 * @param version       the release
 * @param commit        its commit, abbreviated
 * @param date          when it was released, as ISO date text ({@code 2026-12-22})
 * @param rounds        the package's rounds
 * @param reproduced    how many of them reproduced
 * @param packageSha256 the SHA-256 of the package it replayed
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReplicationVerdict(
    String version,
    String commit,
    String date,
    int rounds,
    int reproduced,
    String packageSha256) {
}
