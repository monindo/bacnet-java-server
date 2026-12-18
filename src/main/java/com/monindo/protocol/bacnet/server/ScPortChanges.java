package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.ReinitializedState;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The effective configuration of the port at activation: the values to persist, whether or not each one changed.
 * Certificates are PEM text (public data); there is no private key in it (see {@link ScCsrSigner}).
 *
 * @param trigger                  what activated the changes: ACTIVATE_CHANGES or WARMSTART
 * @param primaryHub               SC_Primary_Hub_URI
 * @param failoverHub              SC_Failover_Hub_URI, empty for none
 * @param minimumReconnect         SC_Minimum_Reconnect_Time
 * @param maximumReconnect         SC_Maximum_Reconnect_Time
 * @param connectWait              SC_Connect_Wait_Timeout
 * @param disconnectWait           SC_Disconnect_Wait_Timeout
 * @param heartbeat                SC_Heartbeat_Timeout
 * @param directConnectInitiate    SC_Direct_Connect_Initiate_Enable
 * @param directConnectAccept      SC_Direct_Connect_Accept_Enable (false when the node does not accept)
 * @param directConnectAcceptUris  SC_Direct_Connect_Accept_URIs
 * @param hubFunctionEnable        SC_Hub_Function_Enable (false when the server has no hub function)
 * @param operationalCertificate   the operational certificate file's PEM text, empty when the file is empty
 * @param issuerCertificates       the PEM text of each non-empty issuer certificate file (at most two)
 */
public record ScPortChanges(ReinitializedState trigger, URI primaryHub, Optional<URI> failoverHub,
                            Duration minimumReconnect, Duration maximumReconnect, Duration connectWait,
                            Duration disconnectWait, Duration heartbeat, boolean directConnectInitiate,
                            boolean directConnectAccept, List<URI> directConnectAcceptUris,
                            boolean hubFunctionEnable, Optional<String> operationalCertificate,
                            List<String> issuerCertificates) {

    /**
     * Checks the components, and copies the lists.
     *
     * @throws NullPointerException if {@code trigger}, {@code primaryHub}, an {@code Optional} or a list is
     *                              {@code null}
     */
    public ScPortChanges {
        Objects.requireNonNull(trigger, "trigger");
        Objects.requireNonNull(primaryHub, "primaryHub");
        Objects.requireNonNull(failoverHub, "failoverHub");
        directConnectAcceptUris = List.copyOf(directConnectAcceptUris);
        issuerCertificates = List.copyOf(issuerCertificates);
        Objects.requireNonNull(operationalCertificate, "operationalCertificate");
    }

    /** Without the certificate text: it is public, but long and of no use in a log line. */
    @Override
    public String toString() {
        return "ScPortChanges[" + trigger + ", primary " + primaryHub + ", failover " + failoverHub.orElse(null)
                + ", certificates " + (operationalCertificate.isPresent() ? 1 : 0) + "+" + issuerCertificates.size()
                + "]";
    }
}
