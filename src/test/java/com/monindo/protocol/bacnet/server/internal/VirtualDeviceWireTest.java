package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A gateway (device 4100, network 100) with virtual devices 5001 (MAC 001389) and 5002 (MAC 00138a) on virtual
 * network 2001 (0x07d1); a UDP socket plays the real network and receives the gateway's broadcasts.
 */
class VirtualDeviceWireTest {

    private static final HexFormat HEX = HexFormat.of();
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private DatagramSocket wire;
    private VirtualNetwork network;
    private BACnetNode gatewayNode;
    private BACnetServer gateway;
    private final List<BACnetNode> nodes = new ArrayList<>();
    private final List<BACnetServer> servers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        wire = new DatagramSocket(0, LOOPBACK);
        network = VirtualNetwork.builder(2001).build();
        gatewayNode = BACnetNode.builder().bindAddress(LOOPBACK).port(0).broadcastAddress(LOOPBACK)
                .broadcastPort(wire.getLocalPort()).networkNumber(100).routeTo(network)
                .device(4100, "gateway").vendor(999, "bacnet-server tests").build();
        gateway = BACnetServer.builder().node(gatewayNode).announceOnStart(false).build();
        gateway.start();
        receive(300);
    }

    private void start(int instance, boolean announce) throws Exception {
        BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(instance, "device " + instance)
                .vendor(999, "bacnet-server tests").build();
        BACnetServer server = BACnetServer.builder().node(node).announceOnStart(announce).build();
        nodes.add(node);
        servers.add(server);
        server.start();
    }

    @AfterEach
    void tearDown() {
        servers.forEach(BACnetServer::close);
        nodes.forEach(BACnetNode::close);
        gateway.close();
        gatewayNode.close();
        network.close();
        wire.close();
    }

    private void send(String npdu, boolean broadcast) throws Exception {
        byte[] b = HEX.parseHex("81" + (broadcast ? "0b" : "0a") + String.format("%04x", 4 + npdu.length() / 2)
                + npdu);
        wire.send(new DatagramPacket(b, b.length, gatewayNode.localAddress().orElseThrow()));
    }

    private List<String> receive(long millis) throws Exception {
        List<String> got = new ArrayList<>();
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            wire.setSoTimeout((int) Math.max(1, end - System.currentTimeMillis()));
            DatagramPacket p = new DatagramPacket(new byte[1600], 1600);
            try {
                wire.receive(p);
            } catch (SocketTimeoutException e) {
                break;
            }
            got.add(HEX.formatHex(Arrays.copyOf(p.getData(), p.getLength())));
        }
        return got;
    }

    @Test
    @Requirement({"REQ-VDEV-004", "REQ-VDEV-001"})
    void aVirtualDeviceAnnouncesItselfToTheWholeInternetworkWhenItStarts() throws Exception {
        start(5001, true);
        List<String> got = receive(1000);
        // global broadcast forwarded by the router: DNET 0xFFFF kept, SNET 2001 / SADR 001389 added
        assertThat(got).anySatisfy(h -> assertThat(h).startsWith("810b").contains("ffff00" + "07d103001389")
                .contains("c402001389"));
    }

    @Test
    @Requirement("REQ-VDEV-005")
    void aLocalWhoIsReachesTheGatewayOnly() throws Exception {
        start(5001, false);
        start(5002, false);
        send("01001008", true);
        List<String> got = receive(1000);
        assertThat(got).anySatisfy(h -> assertThat(h).contains("c402001004"));
        assertThat(got).noneSatisfy(h -> assertThat(h).contains("07d1"));
    }

    @Test
    @Requirement("REQ-VDEV-003")
    void aVirtualDeviceAnswersOnlyForItself() throws Exception {
        start(5001, false);
        start(5002, false);
        // Who-Is 5002..5002 sent to device 5001: no answer
        send("012407d103001389ff" + "10080a138a1a138a", false);
        assertThat(receive(800)).noneSatisfy(h -> assertThat(h).contains("c40200138a"));
        // Who-Is 5001..5001 sent to device 5001: its I-Am, through the router
        send("012407d103001389ff" + "10080a13891a1389", false);
        assertThat(receive(1000)).anySatisfy(h -> assertThat(h).contains("07d103001389").contains("c402001389"));
        // ReadProperty of an object that device 5001 does not hold: Error object / unknown-object
        send("012407d103001389ff" + "0005070c" + "0c008003e7" + "1955", false);
        assertThat(receive(1000)).anySatisfy(h -> assertThat(h).contains("07d103001389")
                .contains("50070c" + "9101" + "911f"));
    }
}
