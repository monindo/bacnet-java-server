package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.EdeCollector;
import com.monindo.protocol.bacnet.ede.EdeDocument;
import com.monindo.protocol.bacnet.ede.EdeHeader;
import com.monindo.protocol.bacnet.ede.EdeLayout;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeStateText;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.link.InMemoryNetwork;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.EdeDevice;
import com.monindo.protocol.bacnet.server.EdeImport;
import com.monindo.protocol.bacnet.server.EdeImportException;
import com.monindo.protocol.bacnet.server.EdeImportIssue;
import com.monindo.protocol.bacnet.server.EdeImportOptions;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The whole chain on an in-memory network: an EDE set of three devices loads into virtual devices behind one gateway,
 * the library's collector reads each device back, and the collected set equals the loaded one on the kept columns.
 */
@Timeout(60)
class EdeImportLoopbackTest {

    private static final int VIRTUAL_NETWORK = 2101;
    private static final byte[] GATEWAY_MAC = {1};
    private static final int[] DEVICES = {6101, 6102, 6103};

    private static ObjectIdentifier id(ObjectType type, int instance) {
        return ObjectIdentifier.of(type, instance);
    }

    private static EdePoint.Builder row(int device, ObjectType type, int instance, String name) {
        return EdePoint.builder(device, id(type, instance)).keyName(device + "." + name).objectName(name);
    }

    /** Three devices; each has a Device row, kept rows of every family, a Schedule and a multi-state row without texts. */
    private static EdeSet plant() {
        List<EdePoint.Builder> rows = new ArrayList<>();
        for (int d : DEVICES) {
            rows.add(row(d, ObjectType.DEVICE, d, "plant device " + d).description("Device " + d)
                    .settable(false).supportsCov(false));
            rows.add(row(d, ObjectType.ANALOG_INPUT, 1, "supply " + d).description("Supply, °C").unitCode(62)
                    .minPresentValue(0).maxPresentValue(120).presentValueDefault(55.5).settable(false));
            rows.add(row(d, ObjectType.ANALOG_OUTPUT, 1, "valve " + d).unitCode(98).minPresentValue(0)
                    .maxPresentValue(100).presentValueDefault(40).settable(true));
            rows.add(row(d, ObjectType.ANALOG_VALUE, 1, "slope " + d).unitCode(95).presentValueDefault(1.25));
            rows.add(row(d, ObjectType.ANALOG_VALUE, 2, "hours " + d).unitCode(71).settable(false));
            rows.add(row(d, ObjectType.BINARY_INPUT, 1, "flame " + d).stateTextReference(1).settable(false));
            rows.add(row(d, ObjectType.BINARY_OUTPUT, 1, "pump " + d).stateTextReference(2).presentValueDefault(1)
                    .settable(true));
            rows.add(row(d, ObjectType.MULTI_STATE_VALUE, 1, "mode " + d).stateTextReference(3)
                    .presentValueDefault(2).settable(true));
            rows.add(row(d, ObjectType.MULTI_STATE_INPUT, 1, "stage " + d).stateTextReference(4).settable(false));
            rows.add(row(d, ObjectType.SCHEDULE, 1, "schedule " + d));
            rows.add(row(d, ObjectType.MULTI_STATE_VALUE, 2, "spare " + d));
        }
        List<EdeStateText> texts = List.of(new EdeStateText(1, List.of("Off", "On")),
                new EdeStateText(2, List.of("Stop", "Run")),
                new EdeStateText(3, List.of("Auto", "Manual", "Off")),
                new EdeStateText(4, List.of("Off", "Low", "High")));
        return EdeSet.of(new EdeDocument(new EdeHeader("Loopback plant", "1", "2026-12-19", "tests",
                EdeLayout.V2_3), rows.stream().map(EdePoint.Builder::build).toList()), texts);
    }

    private static EdePoint point(EdeSet set, int device, ObjectIdentifier object) {
        return set.document().points().stream()
                .filter(p -> p.deviceInstance() == device && p.object().equals(object)).findFirst().orElseThrow();
    }

    private static boolean commandable(EdePoint loaded) {
        ObjectType t = loaded.object().type();
        return t.equals(ObjectType.ANALOG_OUTPUT) || t.equals(ObjectType.BINARY_OUTPUT)
                || t.equals(ObjectType.MULTI_STATE_OUTPUT) || loaded.settable().orElse(false)
                && !t.equals(ObjectType.ANALOG_INPUT) && !t.equals(ObjectType.BINARY_INPUT)
                && !t.equals(ObjectType.MULTI_STATE_INPUT);
    }

    @Test
    @Requirement({"REQ-EDE-101", "REQ-EDE-102", "REQ-EDE-110"})
    void aSetLoadsIntoAGatewayAndTheCollectorReadsTheSameSetBack() throws Exception {
        EdeSet loaded = plant();
        List<EdeDevice> devices = EdeImport.devices(loaded, EdeImportOptions.DEFAULT);
        assertThat(devices).extracting(EdeDevice::instance).containsExactly(6101, 6102, 6103);
        assertThat(devices.get(0).issues()).containsExactly(
                new EdeImportIssue(6101, Optional.of(id(ObjectType.SCHEDULE, 1)), 4,
                        EdeImportIssue.Reason.UNSUPPORTED_TYPE),
                new EdeImportIssue(6101, Optional.of(id(ObjectType.MULTI_STATE_VALUE, 2)), 14,
                        EdeImportIssue.Reason.NO_STATES));
        assertThatThrownBy(() -> EdeImport.devices(loaded, EdeImportOptions.DEFAULT.withStrict(true)))
                .isInstanceOf(EdeImportException.class);

        VirtualNetwork network = VirtualNetwork.builder(VIRTUAL_NETWORK).build();
        List<AutoCloseable> open = new ArrayList<>();
        try (InMemoryNetwork link = new InMemoryNetwork()) {
            BACnetNode gatewayNode = BACnetNode.builder().dataLink(link.link(GATEWAY_MAC)).networkNumber(100)
                    .routeTo(network).device(4300, "ede gateway").vendor(999, "bacnet-server tests").build();
            open.add(gatewayNode);
            BACnetServer gateway = BACnetServer.builder().node(gatewayNode).announceOnStart(false).build();
            open.add(gateway);
            gateway.start();
            for (EdeDevice d : devices) {
                BACnetNode.Builder node = BACnetNode.builder().virtualNetwork(network)
                        .device(d.instance(), d.name().orElseThrow()).vendor(999, "bacnet-server tests");
                d.description().ifPresent(node::description);
                BACnetNode built = node.build();
                open.add(built);
                BACnetServer server = BACnetServer.builder().node(built).announceOnStart(false).build();
                open.add(server);
                d.objects().forEach(server::addObject);
                server.start();
            }
            BACnetNode clientNode = BACnetNode.builder().dataLink(link.link(new byte[] {2})).build();
            open.add(clientNode);
            BACnetClient client = BACnetClient.builder().node(clientNode).build();
            open.add(client);
            client.connect();
            for (int d : DEVICES) {
                client.registerDevice(DeviceIdentifier.of(d), BACnetAddress.remote(BACnetAddress.link(GATEWAY_MAC),
                        VIRTUAL_NETWORK, new byte[] {(byte) (d >> 16), (byte) (d >> 8), (byte) d}));
            }

            for (EdeDevice d : devices) {
                DeviceIdentifier device = DeviceIdentifier.of(d.instance());
                EdeSet collected = LoopbackPair.await(EdeCollector.collect(client, device, 100));
                assertThat(collected.warnings()).isEmpty();
                compare(loaded, collected, d);
            }

            DeviceIdentifier first = DeviceIdentifier.of(DEVICES[0]);
            ObjectIdentifier valve = id(ObjectType.ANALOG_OUTPUT, 1);
            assertThat(LoopbackPair.errorOf(client.writeProperty(first, valve,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(10f),
                    Priority.of(8))).errorCode())
                    .as("an import installs no write policy").isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(LoopbackPair.await(client.readProperty(first, valve, PropertyIdentifier.PRESENT_VALUE)))
                    .isEqualTo(new BACnetValue.Real(40f));
        } finally {
            for (int i = open.size() - 1; i >= 0; i--) {
                open.get(i).close();
            }
        }
    }

    /**
     * Settable as a collector reads it back. A read-only value object and a writable one both lack a Priority_Array,
     * so {@code N} on a value object comes back empty: the collector cannot tell them apart without a write.
     */
    private static Optional<Boolean> settableReadBack(EdePoint loaded) {
        ObjectType t = loaded.object().type();
        boolean value = t.equals(ObjectType.ANALOG_VALUE) || t.equals(ObjectType.BINARY_VALUE)
                || t.equals(ObjectType.MULTI_STATE_VALUE);
        return value && loaded.settable().equals(Optional.of(false)) ? Optional.empty() : loaded.settable();
    }

    /** The collected set holds every kept object, and the kept columns of each row are the same. */
    private static void compare(EdeSet loaded, EdeSet collected, EdeDevice device) {
        int d = device.instance();
        List<ObjectIdentifier> collectedObjects = collected.document().points().stream().map(EdePoint::object)
                .toList();
        assertThat(collectedObjects).containsAll(device.points().keySet())
                .doesNotContain(id(ObjectType.SCHEDULE, 1), id(ObjectType.MULTI_STATE_VALUE, 2));
        for (ObjectIdentifier object : device.points().keySet()) {
            EdePoint in = point(loaded, d, object);
            EdePoint out = point(collected, d, object);
            assertThat(out.objectName()).as("name of %s", object).isEqualTo(in.objectName());
            assertThat(out.description()).as("description of %s", object).isEqualTo(in.description());
            if (object.type().equals(ObjectType.DEVICE)) {
                continue;
            }
            assertThat(out.unitCode()).as("units of %s", object).isEqualTo(in.unitCode());
            assertThat(out.minPresentValue()).as("min of %s", object).isEqualTo(in.minPresentValue());
            assertThat(out.maxPresentValue()).as("max of %s", object).isEqualTo(in.maxPresentValue());
            assertThat(out.settable()).as("settable of %s", object).isEqualTo(settableReadBack(in));
            assertThat(collected.stateTexts(out)).as("state texts of %s", object).isEqualTo(loaded.stateTexts(in));
            if (commandable(in)) {
                assertThat(out.presentValueDefault()).as("default of %s", object).isEqualTo(in.presentValueDefault());
            }
        }
    }
}
