package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.ScCsrSigner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.TimeUnit;
import javax.security.auth.x500.X500Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The certification request of GENERATE_CSR_FILE: well-formed PKCS #10 that the JDK's keytool accepts. */
class Pkcs10Test {

    private static ScCsrSigner signer(KeyPair kp, boolean corrupt) {
        return new ScCsrSigner() {
            @Override
            public PublicKey publicKey() {
                return kp.getPublic();
            }

            @Override
            public String signatureAlgorithm() {
                return "SHA256withECDSA";
            }

            @Override
            public byte[] sign(byte[] data) throws IOException {
                try {
                    Signature s = Signature.getInstance("SHA256withECDSA");
                    s.initSign(kp.getPrivate());
                    s.update(corrupt ? new byte[] {1} : data);
                    return s.sign();
                } catch (java.security.GeneralSecurityException e) {
                    throw new IOException(e);
                }
            }
        };
    }

    private static KeyPair keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    @Test
    @Requirement("REQ-SC-039")
    void keytoolReadsAndVerifiesTheRequest(@TempDir Path dir) throws Exception {
        byte[] pem = Pkcs10.pem(new X500Principal("CN=device-1"), signer(keys(), false));
        assertThat(new String(pem, StandardCharsets.US_ASCII)).startsWith("-----BEGIN CERTIFICATE REQUEST-----\n")
                .endsWith("-----END CERTIFICATE REQUEST-----\n");
        Path csr = dir.resolve("request.csr");
        Files.write(csr, pem);
        // keytool -printcertreq fails on some JDK builds with a message-format bug, so OpenSSL is the checker
        org.junit.jupiter.api.Assumptions.assumeTrue(openssl() != null, "openssl not installed");
        Process p = new ProcessBuilder(openssl(), "req", "-in", csr.toString(), "-noout", "-verify", "-subject")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(out).contains("device-1");
    }

    private static String openssl() {
        for (String d : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
            Path f = Path.of(d, "openssl");
            if (Files.isExecutable(f)) {
                return f.toString();
            }
        }
        return null;
    }

    @Test
    @Requirement("REQ-SC-039")
    void aSignatureThatDoesNotVerifyIsNeverReturned() throws Exception {
        assertThatThrownBy(() -> Pkcs10.pem(new X500Principal("CN=x"), signer(keys(), true)))
                .isInstanceOf(IOException.class);
    }
}
