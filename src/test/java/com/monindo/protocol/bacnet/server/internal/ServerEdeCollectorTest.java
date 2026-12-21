package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.client.EdeCollector;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdeCodeText;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeReadOptions;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeWriteOptions;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The EDE set that the library's client collects from the library's server matches the objects of the server. */
@Timeout(60)
class ServerEdeCollectorTest {

    private static ObjectIdentifier id(ObjectType type, int instance) {
        return ObjectIdentifier.of(type, instance);
    }

    private static EdePoint point(EdeSet set, ObjectIdentifier object) {
        return set.document().points().stream().filter(p -> p.object().equals(object)).findFirst().orElseThrow();
    }

    @Test
    void theCollectedSetMatchesTheObjectsAndReadsBackAfterAWrite(@TempDir Path dir) throws Exception {
        try (LoopbackPair pair = LoopbackPair.start(b -> { }, s -> {
            s.addObject(LocalObject.binaryValue(1, "Alarm copy").texts("alarm", "normal").build());
            s.addObject(LocalObject.multiStateInput(1, "Mode feedback", 3)
                    .stateText(List.of("off", "auto", "manual")).build());
            s.addObject(LocalObject.multiStateValue(2, "Speed", 2).stateText(List.of("low", "high")).build());
        })) {
            List<ObjectIdentifier> objects = LoopbackPair.await(pair.client.readObjectList(ServerLoopbackTest.DEVICE));
            EdeSet set = LoopbackPair.await(EdeCollector.collect(pair.client, ServerLoopbackTest.DEVICE, 100));

            assertThat(set.warnings()).isEmpty();
            assertThat(set.document().points()).extracting(EdePoint::object).containsExactlyElementsOf(objects);
            assertThat(set.document().header().projectName()).isEqualTo("Services server");

            EdePoint device = point(set, id(ObjectType.DEVICE, ServerLoopbackTest.INSTANCE));
            assertThat(device.settable()).contains(false);
            assertThat(device.supportsCov()).contains(false);

            EdePoint ai = point(set, id(ObjectType.ANALOG_INPUT, 1));
            assertThat(ai.keyName()).isEqualTo("Outside air");
            assertThat(ai.objectName()).isEqualTo("Outside air");
            assertThat(ai.description()).contains("Outside air temperature");
            assertThat(ai.unitCode()).hasValue(62);
            assertThat(ai.settable()).contains(false);
            assertThat(ai.supportsCov()).as("the server executes SubscribeCOV").isEmpty();

            EdePoint ao = point(set, id(ObjectType.ANALOG_OUTPUT, 1));
            assertThat(ao.settable()).contains(true);
            assertThat(ao.presentValueDefault()).contains(0.0);
            assertThat(ao.minPresentValue()).contains(0.0);
            assertThat(ao.maxPresentValue()).contains(100.0);
            assertThat(ao.unitCode()).hasValue(98);

            EdePoint av = point(set, id(ObjectType.ANALOG_VALUE, 1));
            assertThat(av.settable()).as("a value object without a Priority_Array").isEmpty();
            assertThat(av.presentValueDefault()).isEmpty();
            assertThat(point(set, id(ObjectType.BINARY_OUTPUT, 1)).settable()).contains(true);
            assertThat(point(set, id(ObjectType.MULTI_STATE_VALUE, 1)).settable()).contains(true);
            assertThat(point(set, id(ObjectType.MULTI_STATE_VALUE, 2)).settable()).isEmpty();

            EdePoint bi = point(set, id(ObjectType.BINARY_INPUT, 1));
            EdePoint bv = point(set, id(ObjectType.BINARY_VALUE, 1));
            assertThat(set.stateTexts(bi)).contains(List.of("normal", "alarm"));
            assertThat(bv.stateTextReference()).isEqualTo(bi.stateTextReference());
            EdePoint msv = point(set, id(ObjectType.MULTI_STATE_VALUE, 1));
            EdePoint msi = point(set, id(ObjectType.MULTI_STATE_INPUT, 1));
            assertThat(set.stateTexts(msv)).contains(List.of("off", "auto", "manual"));
            assertThat(msi.stateTextReference()).isEqualTo(msv.stateTextReference());
            assertThat(set.stateTexts(point(set, id(ObjectType.MULTI_STATE_VALUE, 2)))).contains(List.of("low",
                    "high"));
            assertThat(set.stateTexts()).hasSize(3);

            assertThat(set.units()).contains(new EdeCodeText(62, "degrees-celsius"), new EdeCodeText(98, "percent"));
            assertThat(set.objectTypes()).contains(new EdeCodeText(8, "device"),
                    new EdeCodeText(13, "multi-state-input"));

            Ede.writeSet(set, dir, "Loopback", EdeWriteOptions.DEFAULT);
            assertThat(Ede.readSet(dir, "Loopback", EdeReadOptions.of(StandardCharsets.UTF_8))).isEqualTo(set);
        }
    }
}
