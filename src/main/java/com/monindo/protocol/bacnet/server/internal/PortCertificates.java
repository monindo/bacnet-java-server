package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import java.io.ByteArrayInputStream;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * VALIDATE_CHANGES on the certificate files (135-2020cc, 12.56.Y24/Y25/Y28 and the addendum ci error table): the
 * operational certificate is well formed, currently valid and directly signed by one of the issuer certificates. A
 * private key mismatch (UNKNOWN_KEY) and revocation cannot be told here: the library holds no key of the port and no
 * revocation list for it.
 */
final class PortCertificates {

    private PortCertificates() {
    }

    /** One validation error: the class and code of the result, the property at fault and fixed details. */
    record Failure(ErrorClass errorClass, ErrorCode errorCode, PropertyIdentifier property, String details) {
    }

    /**
     * @param operational  the operational certificate file's data, empty when the file is empty (nothing to check)
     * @param issuers      the data of the issuer certificate files (empty ones are skipped)
     * @param nowMillis    the time the validity is checked at
     * @return the first failure, or empty when all is well
     */
    static Optional<Failure> validate(byte[] operational, List<byte[]> issuers, long nowMillis) {
        List<X509Certificate> trust = new ArrayList<>();
        for (int i = 0; i < issuers.size(); i++) {
            byte[] file = issuers.get(i);
            if (file.length == 0) {
                continue;
            }
            try {
                trust.addAll(parse(file));
            } catch (CertificateException e) {
                return Optional.of(new Failure(ErrorClass.SECURITY, ErrorCode.CERTIFICATE_MALFORMED,
                        PropertyIdentifier.ISSUER_CERTIFICATE_FILES, "issuer certificate file " + (i + 1)
                        + " is not a valid certificate"));
            }
        }
        if (operational.length == 0) {
            return Optional.empty();
        }
        List<X509Certificate> chain;
        try {
            chain = parse(operational);
        } catch (CertificateException e) {
            return Optional.of(new Failure(ErrorClass.SECURITY, ErrorCode.CERTIFICATE_MALFORMED,
                    PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE, "the operational certificate file is not a "
                    + "valid certificate"));
        }
        X509Certificate leaf = chain.get(0);
        try {
            leaf.checkValidity(new java.util.Date(nowMillis));
        } catch (CertificateException e) {
            return Optional.of(new Failure(ErrorClass.SECURITY, ErrorCode.CERTIFICATE_EXPIRED,
                    PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE, "the operational certificate is not valid now"));
        }
        for (X509Certificate ca : trust) {
            if (leaf.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) {
                try {
                    leaf.verify(ca.getPublicKey());
                    return Optional.empty();
                } catch (GeneralSecurityException e) {
                    // try the next issuer
                }
            }
        }
        return Optional.of(new Failure(ErrorClass.SECURITY, ErrorCode.CERTIFICATE_INVALID,
                PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE,
                "the operational certificate is not signed by an issuer certificate"));
    }

    private static List<X509Certificate> parse(byte[] data) throws CertificateException {
        var all = CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(data));
        List<X509Certificate> out = new ArrayList<>();
        for (var c : all) {
            if (c instanceof X509Certificate x) {
                out.add(x);
            }
        }
        if (out.isEmpty()) {
            throw new CertificateException("no certificate");
        }
        return out;
    }
}
