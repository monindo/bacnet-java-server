package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The builder rules for the Network Port. */
class BuilderNetworkPortTest {

    @Test
    @Requirement("REQ-SC-037")
    void aBacnetScDeviceNeedsItsNetworkPortAndOnlyThen() {
        TestPki.Identity i = TestPki.shared().valid("node");
        SecureConnect sc = SecureConnect.builder(URI.create("wss://127.0.0.1:1"), UUID.randomUUID())
                .credentials(i.cert(), i.key(), List.of(TestPki.shared().ca())).build();
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "x").vendor(1, "v").secureConnect(sc).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("networkPort");
        ScNetworkPort port = ScNetworkPort.builder(1, "p").certificateFiles(10).build();
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "x").vendor(1, "v").bindAllInterfaces()
                .networkPort(port).build()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("secureConnect");
    }
}
