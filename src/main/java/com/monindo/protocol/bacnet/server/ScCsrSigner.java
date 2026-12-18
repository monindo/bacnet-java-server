package com.monindo.protocol.bacnet.server;

import java.io.IOException;
import java.security.PublicKey;

/**
 * Signs a PKCS #10 certificate signing request with a private key the <em>integrator</em> holds. The library never
 * generates, sees or stores a private key of the port: for each GENERATE_CSR_FILE the store hands over a signer for a
 * new key pair (12.56.Y26 requires a new pair every time) and keeps the private key for the operational certificate
 * that will come back.
 */
public interface ScCsrSigner {

    /**
     * The new public key (its encoded form is the request's SubjectPublicKeyInfo).
     *
     * @return the public key
     */
    PublicKey publicKey();

    /**
     * A JCA signature algorithm for the key, for example {@code SHA256withECDSA} or {@code SHA256withRSA}.
     *
     * @return the name of the algorithm
     */
    String signatureAlgorithm();

    /**
     * Signs the DER-encoded CertificationRequestInfo with the private key; the result is the raw JCA signature.
     *
     * @param certificationRequestInfo the DER encoding to sign
     * @return the signature
     * @throws IOException if the key cannot sign
     */
    byte[] sign(byte[] certificationRequestInfo) throws IOException;
}
