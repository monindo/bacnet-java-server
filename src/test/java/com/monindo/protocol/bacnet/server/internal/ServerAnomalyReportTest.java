package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.anomaly.AnomalyLog;
import com.monindo.protocol.bacnet.anomaly.AnomalyReplay;
import com.monindo.protocol.bacnet.anomaly.AnomalyReport;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Hex;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A server with anomaly reports: what it logs for a malformed request. */
@Timeout(30)
class ServerAnomalyReportTest {

    private static final String SECRET = Hex.hex("secret".getBytes(StandardCharsets.US_ASCII));

    private final List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();
    private ServerWireTest.Probe probe;
    private BACnetServer server;
    private AnomalyLog log;

    @BeforeEach
    void setUp() throws Exception {
        log = AnomalyLog.capture();
        probe = new ServerWireTest.Probe();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        probe.close();
        log.close();
    }

    @Test
    void aMalformedRequestRunByAWorkerIsReportedWithItsParameters() throws Exception {
        start(true);
        byte[] cut = Hex.bytes("0c0080"); // an object identifier cut after two octets
        sendConfirmed(3, ServiceChoice.READ_PROPERTY, cut);
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        String line = log.line(0);
        assertThat(line).contains("https://github.com/monindo/bacnet-java-server/issues/new?");
        AnomalyReport report = AnomalyLog.parse(line);
        assertThat(report.role()).isEqualTo("server");
        assertThat(report.frameAtFault().layer()).isEqualTo("service");
        assertThat(report.frameAtFault().octets()).isEqualTo(cut);
        assertThat(report.event().pduType()).hasValue("confirmed-request");
        assertThat(report.event().service()).hasValue("read-property");
        assertThat(line).contains("\"bacnet-server\":");
        assertThat(AnomalyReplay.replay(report)).isInstanceOf(AnomalyReplay.Outcome.Refused.class);
        assertThat(detailOf(DiagnosticEvent.Kind.MALFORMED_DATAGRAM)).endsWith("(report " + report.id() + ")");
    }

    @Test
    void thePasswordOfAMalformedDeviceControlRequestIsNotInTheReport() throws Exception {
        start(true);
        // disable, password "secret", then a context tag 3 without its octet
        sendConfirmed(4, ServiceChoice.DEVICE_COMMUNICATION_CONTROL, Hex.bytes("1901" + "2d0700" + SECRET + "39"));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        String line = log.line(0);
        assertThat(line).doesNotContain(SECRET).doesNotContain("secret");
        AnomalyReport report = AnomalyLog.parse(line);
        assertThat(Hex.hex(report.frameAtFault().octets())).startsWith("1901" + "2d0700" + "78".repeat(6));
        assertThat(report.frameAtFault().redacted()).isNotEmpty()
                .allSatisfy(r -> assertThat(r.why()).isEqualTo("password"));
    }

    @Test
    void aMalformedUnconfirmedRequestIsReportedWithTheWholeFrame() throws Exception {
        start(true);
        probe.send(Frames.unicast(BACnetAddress.ip(server.localAddress()), false,
                new Apdu.UnconfirmedRequest(ServiceChoice.WHO_IS, Hex.bytes("09"))), server.localAddress());
        AnomalyReport report = log.report(0);
        assertThat(report.frameAtFault().layer()).isEqualTo("bvlc");
        assertThat(report.event().service()).hasValue("who-is");
        assertThat(report.dataLink()).isEqualTo("bip");
    }

    @Test
    void withoutTheOptionNothingIsLogged() throws Exception {
        start(false);
        sendConfirmed(5, ServiceChoice.READ_PROPERTY, Hex.bytes("0c0080"));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        assertThat(detailOf(DiagnosticEvent.Kind.MALFORMED_DATAGRAM)).doesNotContain("(report");
        assertThat(log.lines()).isEmpty();
    }

    @Test
    void onASharedNodeTheNodeDecides() throws Exception {
        BACnetNode node = BACnetNode.builder().bindAddress(InetAddress.getLoopbackAddress()).port(0)
                .device(ServerLoopbackTest.INSTANCE, "shared").vendor(999, "tests").build();
        try {
            assertThatThrownBy(() -> BACnetServer.builder().node(node).anomalyReports(true).build())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("anomalyReports");
        } finally {
            node.close();
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private void start(boolean reports) throws Exception {
        server = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "Anomaly server")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(probe.port())
                .announceOnStart(false)
                .apduTimeout(Duration.ofMillis(300))
                .retries(1)
                .diagnosticListener(events::add)
                .anomalyReports(reports)
                .build();
        server.start();
    }

    private void sendConfirmed(int invokeId, int service, byte[] params) throws Exception {
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, true, 0, 5, invokeId, 0, 0, service,
                params);
        probe.send(Frames.unicast(BACnetAddress.ip(server.localAddress()), true, c), server.localAddress());
    }

    private String detailOf(DiagnosticEvent.Kind kind) throws InterruptedException {
        for (int i = 0; i < 250; i++) {
            for (DiagnosticEvent e : events) {
                if (e.kind() == kind) {
                    return e.detail();
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no " + kind + " event: " + events);
    }
}
