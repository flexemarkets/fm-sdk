package fm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A release of fm-server.
 *
 * @param version its version, e.g. {@code 4.76.0}
 * @param commit  its commit, abbreviated
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReplicationRelease(String version, String commit) {
}
