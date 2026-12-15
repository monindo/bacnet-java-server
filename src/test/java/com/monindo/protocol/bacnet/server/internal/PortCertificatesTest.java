package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

/** VALIDATE_CHANGES on the certificate files. */
class PortCertificatesTest {

    private static final TestPki PKI = TestPki.shared();

    private static byte[] bytes(java.nio.file.Path p) throws Exception {
        return Files.readAllBytes(p);
    }

    @Test
    @Requirement("REQ-SC-039")
    void aCertificateSignedByAnIssuerPasses() throws Exception {
        assertThat(PortCertificates.validate(bytes(PKI.valid("n").cert()), List.of(bytes(PKI.ca()), new byte[0]),
                System.currentTimeMillis())).isEmpty();
        assertThat(PortCertificates.validate(new byte[0], List.of(new byte[0], new byte[0]),
                System.currentTimeMillis())).isEmpty();
    }

    @Test
    @Requirement("REQ-SC-039")
    void badCertificatesAreNamedByTheirFault() throws Exception {
        PKI.signedByOtherCa(); // generated now, so that 'now' below is after its notBefore
        long now = System.currentTimeMillis() + 60_000;
        var expired = PortCertificates.validate(bytes(PKI.expired().cert()), List.of(bytes(PKI.ca())), now);
        assertThat(expired).get().satisfies(f -> {
            assertThat(f.errorCode()).isEqualTo(ErrorCode.CERTIFICATE_EXPIRED);
            assertThat(f.property()).isEqualTo(PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE);
        });
        var other = PortCertificates.validate(bytes(PKI.signedByOtherCa().cert()), List.of(bytes(PKI.ca())), now);
        assertThat(other).get().extracting(PortCertificates.Failure::errorCode).isEqualTo(ErrorCode.CERTIFICATE_INVALID);
        var malformed = PortCertificates.validate("not a certificate".getBytes(), List.of(bytes(PKI.ca())), now);
        assertThat(malformed).get().extracting(PortCertificates.Failure::errorCode)
                .isEqualTo(ErrorCode.CERTIFICATE_MALFORMED);
        var badIssuer = PortCertificates.validate(bytes(PKI.valid("n").cert()), List.of("junk".getBytes()), now);
        assertThat(badIssuer).get().extracting(PortCertificates.Failure::property)
                .isEqualTo(PropertyIdentifier.ISSUER_CERTIFICATE_FILES);
    }
}
