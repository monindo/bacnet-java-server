package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.ScCsrSigner;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import javax.security.auth.x500.X500Principal;

/**
 * A PKCS #10 certification request (RFC 2986, PEM per RFC 7468 and RFC 5967), built with the JDK only: the subject and
 * the SubjectPublicKeyInfo come from the JDK's own encodings, the rest is a few fixed DER structures. The private key
 * is never seen: the {@link ScCsrSigner} signs. The signature is verified with the public key before the request is
 * returned, so a faulty signer cannot produce a request that a CA would refuse.
 */
final class Pkcs10 {

    private Pkcs10() {
    }

    /** AlgorithmIdentifier DER for the supported JCA names. */
    private static byte[] algorithmIdentifier(String jca) {
        return switch (jca) {
            case "SHA256withECDSA" -> hex("300a06082a8648ce3d040302");
            case "SHA384withECDSA" -> hex("300a06082a8648ce3d040303");
            case "SHA256withRSA" -> hex("300d06092a864886f70d01010b0500");
            case "SHA384withRSA" -> hex("300d06092a864886f70d01010c0500");
            default -> throw new IllegalArgumentException("unsupported signature algorithm " + jca);
        };
    }

    /** The request as PEM text ({@code CERTIFICATE REQUEST}, 64 characters per line, ASCII). */
    static byte[] pem(X500Principal subject, ScCsrSigner signer) throws IOException {
        byte[] der = der(subject, signer);
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der);
        return ("-----BEGIN CERTIFICATE REQUEST-----\n" + body + "\n-----END CERTIFICATE REQUEST-----\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] der(X500Principal subject, ScCsrSigner signer) throws IOException {
        PublicKey key = signer.publicKey();
        String algorithm = signer.signatureAlgorithm();
        byte[] info = sequence(concat(
                hex("020100"),                       // version 0
                subject.getEncoded(),                // subject Name
                key.getEncoded(),                    // SubjectPublicKeyInfo
                hex("a000")));                       // attributes [0], none
        byte[] signature = signer.sign(info);
        try {
            Signature check = Signature.getInstance(algorithm);
            check.initVerify(key);
            check.update(info);
            if (!check.verify(signature)) {
                throw new IOException("the signer's signature does not verify with its public key");
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("cannot check the signer's signature", e);
        }
        byte[] bits = new byte[signature.length + 1]; // BIT STRING: no unused bits, then the signature
        System.arraycopy(signature, 0, bits, 1, signature.length);
        return sequence(concat(info, algorithmIdentifier(algorithm), tlv(0x03, bits)));
    }

    private static byte[] sequence(byte[] content) {
        return tlv(0x30, content);
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int n = content.length;
        if (n < 0x80) {
            out.write(n);
        } else if (n < 0x100) {
            out.write(0x81);
            out.write(n);
        } else if (n < 0x10000) {
            out.write(0x82);
            out.write(n >> 8);
            out.write(n);
        } else {
            out.write(0x83);
            out.write(n >> 16);
            out.write(n >> 8);
            out.write(n);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static byte[] hex(String s) {
        return java.util.HexFormat.of().parseHex(s);
    }
}
