package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The client and the server of this library over BACnet/IPv6, on the loopback address. */
class ServerIpv6Test {

    private static final ObjectIdentifier AV1 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);

    @Test
    void readsAndSubscribesOverIpv6() throws Exception {
        InetAddress loopback = InetAddress.getByName("::1");
        try (DatagramSocket probe = new DatagramSocket(0, loopback)) {
            assertThat(probe.getLocalPort()).isPositive();
        } catch (IOException e) {
            assumeTrue(false, "no IPv6 loopback");
        }
        DeviceIdentifier device = DeviceIdentifier.of(1601);
        try (BACnetServer server = BACnetServer.builder().bindAddress(loopback).port(0)
                .device(1601, "six").vendor(999, "bacnet-server tests").announceOnStart(false).build();
                BACnetClient client = BACnetClient.builder().bindAddress(loopback).port(0).build()) {
            server.addObject(LocalObject.analogValue(1, "value").presentValue(21f).build());
            server.start();
            client.connect();
            client.registerDevice(device, BACnetAddress.ip(server.localAddress()));

            assertThat(client.readProperty(device, AV1, PropertyIdentifier.PRESENT_VALUE).toCompletableFuture()
                    .get(10, TimeUnit.SECONDS)).isEqualTo(new BACnetValue.Real(21f));

            LinkedBlockingQueue<CovNotification> notifications = new LinkedBlockingQueue<>();
            client.subscribeCov(device, AV1, CovOptions.defaults().confirmed(true))
                    .subscribe(new Flow.Subscriber<CovNotification>() {
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(CovNotification item) {
                            notifications.add(item);
                        }

                        @Override
                        public void onError(Throwable throwable) {
                        }

                        @Override
                        public void onComplete() {
                        }
                    });
            assertThat(notifications.poll(10, TimeUnit.SECONDS)).isNotNull();
            server.updatePresentValue(AV1, new BACnetValue.Real(22f));
            assertThat(notifications.poll(10, TimeUnit.SECONDS)).isNotNull();
        }
    }
}
