package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** What-Is-Network-Number to a node that carries a server. */
class ServerNetworkNumberTest {

    /** The hex answer to What-Is-Network-Number, or {@code null} when none comes. */
    private static String ask(int networkNumber, boolean served) throws Exception {
        try (DatagramSocket network = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            network.setSoTimeout(served && networkNumber > 0 ? 3000 : 500);
            BACnetNode.Builder builder = BACnetNode.builder().bindAddress(InetAddress.getLoopbackAddress()).port(0)
                    .broadcastAddress(InetAddress.getLoopbackAddress()).broadcastPort(network.getLocalPort())
                    .device(1234, "numbered").vendor(999, "test");
            if (networkNumber > 0) {
                builder.networkNumber(networkNumber);
            }
            try (BACnetNode node = builder.build();
                    BACnetServer server = BACnetServer.builder().node(node).announceOnStart(false)
                            .peerFilter(peer -> served).build()) {
                server.start();
                byte[] question = HexFormat.of().parseHex("810a0007018012");
                network.send(new DatagramPacket(question, question.length, node.localAddress().orElseThrow()));
                DatagramPacket answer = new DatagramPacket(new byte[64], 64);
                try {
                    network.receive(answer);
                } catch (SocketTimeoutException e) {
                    return null;
                }
                return HexFormat.of().formatHex(Arrays.copyOf(answer.getData(), answer.getLength()));
            }
        }
    }

    @Test
    void answersOnlyWithAKnownNumberAndAServedPeer() throws Exception {
        assertThat(ask(7, true)).isEqualTo("810b000a018013000701");
        assertThat(ask(0, true)).isNull();
        assertThat(ask(7, false)).isNull();
    }
}
