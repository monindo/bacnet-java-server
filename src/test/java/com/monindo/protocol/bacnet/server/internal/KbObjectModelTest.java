package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;

import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The server's objects against the KB's property models ({@code registries/object-properties.json}): every property
 * the KB marks R or W is served, every property the server serves is in the model, and the ones the KB marks W can be
 * written (REQ-OBJ-TL, REQ-OBJ-TL-002, REQ-OBJ-FILE, REQ-OBJ-EVT, REQ-AE-007).
 */
class KbObjectModelTest {

    private static final ObjectIdentifier AV1 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);

    private static Map<String, Map<String, String>> model(String type) {
        Map<String, Object> types = cast(Kb.object("registries/object-properties.json").get("object_types"));
        Map<String, Object> t = cast(types.get(type));
        Map<String, Map<String, String>> out = new java.util.LinkedHashMap<>();
        for (Object row : Kb.array(t, "properties")) {
            Map<String, Object> r = cast(row);
            out.put((String) r.get("property"), Map.of("conformance", (String) r.get("conformance")));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    private static Set<String> names(List<PropertyIdentifier> properties) {
        Set<String> out = new TreeSet<>();
        for (PropertyIdentifier p : properties) {
            out.add(p.name());
        }
        return out;
    }

    /** R and W properties, which every object of the type has. */
    private static Set<String> required(Map<String, Map<String, String>> model) {
        Set<String> out = new TreeSet<>();
        model.forEach((name, row) -> {
            if (row.get("conformance").equals("R") || row.get("conformance").equals("W")) {
                out.add(name);
            }
        });
        return out;
    }

    private static Set<String> writable(Map<String, Map<String, String>> model) {
        Set<String> out = new TreeSet<>();
        model.forEach((name, row) -> {
            if (row.get("conformance").equals("W")) {
                out.add(name);
            }
        });
        return out;
    }

    private static void assertAligned(String type, List<PropertyIdentifier> served) {
        Map<String, Map<String, String>> m = model(type);
        Set<String> have = names(served);
        assertThat(have).as(type + ": served properties missing from the model").isSubsetOf(m.keySet());
        assertThat(have).as(type + ": R and W properties the server does not serve").containsAll(required(m));
    }

    @Test
    @Requirement({"REQ-OBJ-TL", "REQ-OBJ-TL-002"})
    void trendLogsMatchTheModelAndItsWritableProperties() {
        for (LocalObject.Builder b : List.of(
                LocalObject.trendLog(1, "plain"),
                LocalObject.trendLog(2, "triggered").description("d")
                        .logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE),
                LocalObject.trendLog(3, "polled").logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE)
                        .logInterval(Duration.ofSeconds(30)))) {
            TrendLogObject t = new TrendLogObject(b.build(), 100, 1_000);
            assertAligned("trend-log", t.properties());
            for (String w : writable(model("trend-log"))) {
                assertThat(t.isWritable(PropertyIdentifier.byName(w).orElseThrow()))
                        .as(w + " is W in the KB").isTrue();
            }
        }
        TrendLogObject polled = new TrendLogObject(LocalObject.trendLog(3, "polled")
                .logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE).logInterval(Duration.ofSeconds(30))
                .build(), 100, 1_000);
        assertThat(names(polled.properties())).as("Log_Interval is conditional on polling").contains("log-interval")
                .doesNotContain("trigger");
    }

    @Test
    @Requirement({"REQ-OBJ-FILE", "REQ-FILE-004"})
    void filesMatchTheModelAndArchiveIsWritable() {
        FileObject f = new FileObject(LocalObject.file(1, "f").description("d").build(), 100,
                java.time.LocalDateTime.now());
        assertAligned("file", f.properties());
        for (String w : writable(model("file"))) {
            assertThat(f.isWritable(PropertyIdentifier.byName(w).orElseThrow())).as(w).isTrue();
        }
    }

    @Test
    @Requirement({"REQ-OBJ-EVT", "REQ-AE-007"})
    void pointsWithEventReportingMatchTheModel() {
        LocalObject.EventReporting alarm = LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100);
        List<PointObject> points = new ArrayList<>(List.of(
                new PointObject(LocalObject.analogValue(1, "plain").build()),
                new PointObject(LocalObject.analogValue(2, "events").eventReporting(alarm).build()),
                new PointObject(LocalObject.analogInput(3, "limits").eventReporting(alarm)
                        .outOfRange(new LocalObject.OutOfRange(10f, 1f, 1f, true, true, 0)).build()),
                new PointObject(LocalObject.analogOutput(4, "out").eventReporting(alarm)
                        .outOfRange(new LocalObject.OutOfRange(10f, 1f, 1f, true, true, 0)).build()),
                new PointObject(LocalObject.binaryInput(5, "bi").eventReporting(alarm).build()),
                new PointObject(LocalObject.multiStateValue(6, "mv", 3).eventReporting(alarm).build())));
        String[] types = {"analog-value", "analog-value", "analog-input", "analog-output", "binary-input",
                "multi-state-value"};
        for (int i = 0; i < points.size(); i++) {
            assertAligned(types[i], points.get(i).properties());
        }
        // The out-of-range properties are the model's conditional ones: served exactly when the algorithm is.
        Set<String> limits = Set.of("high-limit", "low-limit", "deadband", "limit-enable", "time-delay");
        assertThat(names(points.get(2).properties())).containsAll(limits);
        assertThat(names(points.get(1).properties())).doesNotContainAnyElementsOf(limits);
        assertThat(model("analog-input").keySet()).containsAll(limits);
        for (String p : limits) {
            assertThat(points.get(2).isEventWritable(PropertyIdentifier.byName(p).orElseThrow())).as(p)
                    .isTrue();
        }
    }

    @Test
    @Requirement("REQ-OBJ-FILE")
    void archiveIsSetByAChangeAndClearedByTheArchiver() throws Exception {
        java.time.LocalDateTime now = java.time.LocalDateTime.of(2026, 12, 6, 10, 0);
        FileObject f = new FileObject(LocalObject.file(1, "f").build(), 100, now);
        assertThat(f.read(PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(false));
        f.write(-1, new byte[] {1}, now);
        assertThat(f.read(PropertyIdentifier.ARCHIVE)).as("modified since the last archive")
                .isEqualTo(new BACnetValue.Bool(true));
        f.writeArchive(new BACnetValue.Bool(false));
        assertThat(f.read(PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(false));
        f.replace(new byte[] {2}, now);
        assertThat(f.read(PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(true));
        assertThatThrownBy(() -> f.writeArchive(new BACnetValue.Unsigned(1))).isInstanceOf(PropertyException.class);
        assertThat(f.isWritable(PropertyIdentifier.READ_ONLY)).isFalse();
    }
}
