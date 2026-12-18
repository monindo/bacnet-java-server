package com.monindo.protocol.bacnet.server.snippets;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.Blocking;
import com.monindo.protocol.bacnet.link.InMemoryNetwork;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The code examples of the Javadoc. The Javadoc shows the regions between {@code @start} and {@code @end}. The tests
 * run the regions; the examples that serve a documentation address only have to compile. DocsConsistencyTest checks
 * that each example of the Javadoc names a region of this class, and that an inline copy in module-info.java is the
 * same as its region.
 */
class JavadocSnippetsTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    static BACnetServer quickStart() throws BACnetException, UnknownHostException {
        // @start region=quick-start
        BACnetServer server = BACnetServer.builder()
                .bindAddress(InetAddress.getByName("192.0.2.30"))   // the interface on the BACnet network
                .device(260001, "Boiler room")
                .vendor(999, "Example vendor")                      // your Vendor_Identifier
                .build();
        ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
        server.addObject(LocalObject.analogInput(1, "Supply temperature").units(62).build());   // 62: degrees Celsius
        server.start();

        server.updatePresentValue(supply, new BACnetValue.Real(21.5f));   // each time the process changes
        // @end
        return server;
    }

    static void addObjects(BACnetServer server) {
        // @start region=add-objects
        server.addObject(LocalObject.analogInput(1, "Supply temperature")
                .units(62)              // degrees Celsius
                .covIncrement(0.5f)     // a COV notification for each change of 0.5 or more
                .build());
        server.addObject(LocalObject.binaryOutput(1, "Pump").build());   // an output is commandable
        server.addObject(LocalObject.analogValue(1, "Setpoint").presentValue(21f).commandable().build());
        // @end
    }

    @Test
    void servesTheObjects() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork();
             BACnetNode serverNode = BACnetNode.builder().dataLink(network.link(new byte[] {1}))
                     .device(260001, "Boiler room").vendor(999, "Example vendor").build();
             BACnetNode clientNode = BACnetNode.builder().dataLink(network.link(new byte[] {2})).build();
             BACnetServer server = BACnetServer.builder().node(serverNode)
                     .writePolicy(WritePolicy.allowAll()).build();
             BACnetClient client = BACnetClient.builder().node(clientNode).build()) {
            addObjects(server);
            server.start();
            client.connect();
            DeviceIdentifier device = DeviceIdentifier.of(260001);
            ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
            ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);

            server.updatePresentValue(supply, new BACnetValue.Real(21.5f));
            assertThat(Blocking.await(client.readProperty(device, supply, PropertyIdentifier.PRESENT_VALUE), WAIT))
                    .isEqualTo(new BACnetValue.Real(21.5f));

            Blocking.await(client.writeProperty(device, setpoint, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                    new BACnetValue.Real(19f), Priority.of(8)), WAIT);
            assertThat(server.presentValue(setpoint)).isEqualTo(new BACnetValue.Real(19f));
        }
    }

    static WritePolicy writePolicy() throws UnknownHostException {
        // @start region=write-policy
        WritePolicy policy = WritePolicy.fromAddresses(List.of(InetAddress.getByName("192.0.2.10")))  // the supervisor
                .and(write -> write.object().type().equals(ObjectType.ANALOG_VALUE));                   // setpoints only
        // @end
        return policy;
    }

    @Test
    void thePolicyPermitsTheSupervisorOnSetpoints() throws UnknownHostException {
        WritePolicy policy = writePolicy();
        assertThat(policy.permits(write("192.0.2.10", ObjectType.ANALOG_VALUE))).isTrue();
        assertThat(policy.permits(write("192.0.2.10", ObjectType.BINARY_OUTPUT))).isFalse();
        assertThat(policy.permits(write("192.0.2.66", ObjectType.ANALOG_VALUE))).isFalse();
    }

    private static RemoteWrite write(String from, ObjectType type) throws UnknownHostException {
        BACnetAddress peer = BACnetAddress.ip(InetAddress.getByName(from), BACnetAddress.DEFAULT_PORT);
        return new RemoteWrite(Instant.now(), peer, ObjectIdentifier.of(type, 1),
                PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(1f), Priority.of(8));
    }

    @Test
    void serverLimits() {
        // @start region=server-limits
        ServerLimits limits = ServerLimits.builder()
                .maxObjects(50_000)            // a large gateway
                .maxCovSubscriptions(2_000)
                .maxConcurrentRequests(8)
                .build();
        // @end
        assertThat(limits.maxObjects()).isEqualTo(50_000);
        assertThat(limits.maxCovSubscriptions()).isEqualTo(2_000);
        assertThat(limits.maxConcurrentRequests()).isEqualTo(8);
        assertThat(limits.maxQueuedRequests()).isEqualTo(ServerLimits.defaults().maxQueuedRequests());
    }

    @Test
    void theRequesterOfALocalPeerIsItsEndpoint() throws UnknownHostException {
        assertThat(write("192.0.2.10", ObjectType.ANALOG_VALUE).requester())
                .isEqualTo(new InetSocketAddress(InetAddress.getByName("192.0.2.10"), BACnetAddress.DEFAULT_PORT));
    }
}
