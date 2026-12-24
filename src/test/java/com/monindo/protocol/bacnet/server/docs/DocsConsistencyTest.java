package com.monindo.protocol.bacnet.server.docs;

import com.monindo.protocol.bacnet.docs.DocChecks;
import java.io.IOException;
import java.net.URISyntaxException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Documentation consistency of bacnet-server (see {@link DocChecks}, in the bacnet-common test-jar). */
class DocsConsistencyTest {

    static final List<String> MANDATORY = List.of(
            "README.md", "AGENTS.md", "NOTICE", "LICENSE", "docs/README.md", "internal/README.md",
            "internal/bacnet/knowledge-base-consumption.md", "internal/bacnet/requirement-status.csv",
            "internal/bacnet/requirements-coverage.md", "internal/bacnet/feature-matrix.md", "docs/explanation/architecture.md",
            "docs/reference/api-overview.md", "docs/reference/configuration.md", "internal/bacnet/building.md",
            "internal/security/SECURITY_REQUIREMENTS.md", "internal/security/SECURITY_SCOPE.md",
            "internal/security/SECURITY_ARCHITECTURE.md", "internal/security/THREAT_MODEL.md",
            "internal/security/TRUST_BOUNDARIES.md", "internal/security/ATTACK_SURFACE.md",
            "internal/security/SECURITY_DESIGN_DECISIONS.md", "internal/security/INPUT_VALIDATION.md",
            "internal/security/ERROR_HANDLING.md", "internal/security/RESOURCE_MANAGEMENT.md",
            "internal/security/SECURITY_TEST_RESULTS.md", "internal/security/SECURITY_VERIFICATION_MATRIX.md",
            "internal/compliance/IEC_62443_REQUIREMENTS_MAPPING.md", "internal/compliance/RESIDUAL_RISKS.md");

    @Test
    void mandatoryDocumentsExistAndAreIndexed() throws IOException {
        DocChecks.mandatoryDocumentsExistAndAreIndexed(MANDATORY);
    }

    @Test
    void linksAndPathsResolve() throws IOException {
        DocChecks.linksAndPathsResolve();
    }

    @Test
    void publicDocumentsStayPublic() throws IOException {
        DocChecks.publicDocumentsStayPublic();
    }

    @Test
    void changelogIsCurrent() throws IOException {
        DocChecks.changelogIsCurrent();
    }

    @Test
    void securityStatusesAgreeAcrossDocuments() throws IOException {
        DocChecks.securityStatusesAgreeAcrossDocuments();
    }

    @Test
    void javadocSnippetsAreTested() throws IOException {
        DocChecks.javadocSnippetsAreTested();
    }

    @Test
    void javadocCoversTheExportedPackages() throws IOException {
        DocChecks.javadocCoversTheExportedPackages();
    }

    @Test
    void javadocStaysPublic() throws IOException {
        DocChecks.javadocStaysPublic();
    }

    @Test
    void javadocLinkToCommonIsCurrent() throws IOException, URISyntaxException {
        DocChecks.javadocLinkToCommonIsCurrent();
    }

    @Test
    void agentsCommandsMatchTheBuild() throws IOException {
        DocChecks.agentsCommandsMatchTheBuild(List.of("`mvn -B verify`", "`mvn -B verify -Psecurity-scan`", "-Dtest=RequirementsCoverageTest -Dbacnet.regen=true", "-Dbacnet.kb.optional=true"),
                List.of("src/test/java/com/monindo/protocol/bacnet/server/internal/ServerWireTest.java"));
    }
}
