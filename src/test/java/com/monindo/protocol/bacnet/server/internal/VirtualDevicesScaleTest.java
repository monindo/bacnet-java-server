package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 1000 virtual devices behind one gateway in one JVM: the threads stay within the bound of the virtual network, and
 * a global Who-Is is answered by every device within the gateway's I-Am budget.
 */
class VirtualDevicesScaleTest {

    private static final int DEVICES = 1000;
    private static final int I_AM_PER_SECOND = 500;
    /** delivery (2) + scheduler (1) + callbacks (4) + request workers (4): the defaults of a virtual network. */
    private static final int THREAD_BOUND = 2 + 1 + 4 + 4;

    private static int liveThreads() {
        return Thread.getAllStackTraces().size();
    }

    @Test
    @Requirement("REQ-VDEV-011")
    void runsAThousandDevicesOnAFixedThreadBudgetAndAnswersAWhoIsWithinTheIAmBudget() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        List<BACnetServer> servers = new ArrayList<>();
        List<BACnetNode> nodes = new ArrayList<>();
        try (DatagramSocket wire = new DatagramSocket(0, loopback);
             VirtualNetwork network = VirtualNetwork.builder(2001).maxIAmPerSecond(I_AM_PER_SECOND).build();
             BACnetNode gateway = BACnetNode.builder().bindAddress(loopback).port(0).broadcastAddress(loopback)
                     .broadcastPort(wire.getLocalPort()).networkNumber(100).routeTo(network)
                     .device(4100, "gateway").vendor(999, "bacnet-server tests").build()) {
            wire.setReceiveBufferSize(4 << 20);
            gateway.start();
            Thread.sleep(200);
            int before = liveThreads();
            for (int i = 0; i < DEVICES; i++) {
                int instance = 10_000 + i;
                BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(instance, "device " + instance)
                        .vendor(999, "bacnet-server tests").build();
                nodes.add(node);
                BACnetServer server = BACnetServer.builder().node(node).announceOnStart(false).build();
                server.addObject(LocalObject.analogValue(1, "point of " + instance).build());
                servers.add(server);
                server.start();
            }
            assertThat(network.deviceCount()).isEqualTo(DEVICES);
            Thread.sleep(300);

            byte[] whoIs = java.util.HexFormat.of().parseHex("810b000c0120ffff00ff1008");
            wire.send(new DatagramPacket(whoIs, whoIs.length, gateway.localAddress().orElseThrow()));
            Set<Integer> answered = new HashSet<>();
            List<Long> times = new ArrayList<>();
            long start = System.nanoTime();
            long deadline = start + 15_000_000_000L;
            byte[] buf = new byte[1600];
            while (answered.size() < DEVICES && System.nanoTime() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                wire.setSoTimeout(1000);
                try {
                    wire.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                int instance = iAmInstance(p.getData(), p.getLength());
                if (instance >= 10_000 && answered.add(instance)) {
                    times.add(System.nanoTime() - start);
                }
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(answered).hasSize(DEVICES);
            // the budget: no more than the rate in any second (one pacing step of burst)
            for (int i = 0; i < times.size(); i++) {
                long from = times.get(i);
                long inOneSecond = times.stream().filter(t -> t >= from && t < from + 1_000_000_000L).count();
                assertThat(inOneSecond).isLessThanOrEqualTo(I_AM_PER_SECOND + 5L);
            }
            assertThat(elapsedMs).isGreaterThanOrEqualTo(1000L * (DEVICES - I_AM_PER_SECOND) / I_AM_PER_SECOND);

            int added = liveThreads() - before;
            assertThat(added).isLessThanOrEqualTo(THREAD_BOUND);
            assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().startsWith("bacnet-vnode-"));
        } finally {
            servers.forEach(BACnetServer::close);
            nodes.forEach(BACnetNode::close);
        }
    }

    /** The device instance of an I-Am in a BACnet/IP datagram, or -1. */
    private static int iAmInstance(byte[] d, int length) {
        for (int i = 4; i + 6 < length; i++) {
            // I-Am, then the object identifier of a Device (type 8): 0x02, then 6 bits of instance
            if (d[i] == 0x10 && d[i + 1] == 0x00 && d[i + 2] == (byte) 0xC4 && d[i + 3] == 0x02
                    && (d[i + 4] & 0xC0) == 0) {
                return (d[i + 4] & 0x3F) << 16 | (d[i + 5] & 0xFF) << 8 | d[i + 6] & 0xFF;
            }
        }
        return -1;
    }
}
