package com.monindo.protocol.bacnet.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.docs.RequirementsCoverage;
import com.monindo.protocol.bacnet.kb.Kb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Every KB requirement has a status in at least one of the three repositories (bacnet-java-common, bacnet-java-client,
 * bacnet-java-server), so splitting the library lost none. The check lives here because bacnet-server is built last:
 * bacnet-common and bacnet-client do not depend on the repositories downstream of them. The siblings are found under
 * {@code -Dbacnet.siblings.dir} (default: the parent directory). A missing sibling fails the test, unless
 * {@code -Dbacnet.siblings.optional=true}, which skips it (reported as skipped, never as passed).
 */
class RequirementsPartitionTest {

    static final List<String> REPOSITORIES = List.of("bacnet-java-common", "bacnet-java-client", "bacnet-java-server");

    @Test
    void everyKbRequirementIsListedByAtLeastOneRepository() throws Exception {
        Map<String, String> kb = RequirementsCoverage.kbTitles();
        Set<String> listed = new TreeSet<>();
        for (String repo : REPOSITORIES) {
            Path csv = siblings().resolve(repo).resolve("internal/bacnet/requirement-status.csv");
            for (RequirementsCoverage.Row r : RequirementsCoverage.readStatusCsv(csv, kb)) {
                listed.add(r.id());
            }
        }
        List<String> missing = new ArrayList<>();
        for (String id : kb.keySet()) {
            if (!listed.contains(id)) {
                missing.add(id);
            }
        }
        assertThat(missing).as("KB requirements without a status in any repository").isEmpty();
        assertThat(kb.keySet()).containsAll(listed);
    }

    private static Path siblings() {
        String configured = System.getProperty("bacnet.siblings.dir");
        Path dir = (configured != null ? Path.of(configured) : Kb.basedir().resolve("..")).toAbsolutePath().normalize();
        for (String repo : REPOSITORIES) {
            if (!Files.isRegularFile(dir.resolve(repo).resolve("internal/bacnet/requirement-status.csv"))) {
                String message = repo + " not found under " + dir + " (set -Dbacnet.siblings.dir)";
                if (Boolean.getBoolean("bacnet.siblings.optional")) {
                    Assumptions.abort(message);
                }
                Assertions.fail(message + "; use -Dbacnet.siblings.optional=true to skip this check");
            }
        }
        return dir;
    }
}
