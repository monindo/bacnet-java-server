package com.monindo.protocol.bacnet.server.simulator;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdeDocument;
import com.monindo.protocol.bacnet.ede.EdeHeader;
import com.monindo.protocol.bacnet.ede.EdeLayout;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeStateText;
import com.monindo.protocol.bacnet.ede.EdeWriteOptions;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * An own EDE set of layout 2.3, written to a directory for the simulator tests. Device {@value #FIRST} has a Device
 * row, analog inputs with and without a range, a commandable output, a writable value, a binary value, a multi-state
 * value and a Schedule row, which the import skips. Device {@value #SECOND} has no Device row.
 */
final class SampleSet {

    static final String PREFIX = "SimPlant";
    static final int FIRST = 6201;
    static final int SECOND = 6202;
    static final String FIRST_NAME = "sim plant boiler";

    static final ObjectIdentifier SUPPLY = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
    static final ObjectIdentifier OUTSIDE = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 2);
    static final ObjectIdentifier VALVE = ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1);
    static final ObjectIdentifier SLOPE = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
    static final ObjectIdentifier SCHEDULE = ObjectIdentifier.of(ObjectType.SCHEDULE, 1);

    private SampleSet() {
    }

    private static EdePoint.Builder row(int device, ObjectIdentifier object, String name) {
        return EdePoint.builder(device, object).keyName(device + "." + name).objectName(name);
    }

    /** The set. */
    static EdeSet set() {
        List<EdePoint> rows = List.of(
                row(FIRST, ObjectIdentifier.of(ObjectType.DEVICE, FIRST), FIRST_NAME).description("Boiler room")
                        .settable(false).supportsCov(false).build(),
                row(FIRST, SUPPLY, "supply").unitCode(62).minPresentValue(0).maxPresentValue(50)
                        .presentValueDefault(21.5).settable(false).build(),
                row(FIRST, OUTSIDE, "outside").unitCode(62).settable(false).build(),
                row(FIRST, VALVE, "valve").unitCode(98).minPresentValue(0).maxPresentValue(100)
                        .presentValueDefault(40).settable(true).build(),
                row(FIRST, SLOPE, "slope").presentValueDefault(1.25).build(),
                row(FIRST, ObjectIdentifier.of(ObjectType.BINARY_VALUE, 1), "pump").stateTextReference(1).build(),
                row(FIRST, ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 1), "mode").stateTextReference(2)
                        .presentValueDefault(2).build(),
                row(FIRST, SCHEDULE, "night").build(),
                row(SECOND, SUPPLY, "second supply").unitCode(62).settable(false).build(),
                row(SECOND, SLOPE, "second slope").build());
        List<EdeStateText> texts = List.of(new EdeStateText(1, List.of("Off", "On")),
                new EdeStateText(2, List.of("Auto", "Manual", "Off")));
        return EdeSet.of(new EdeDocument(new EdeHeader("Simulator tests", "1", "2026-12-20", "tests",
                EdeLayout.V2_3), rows), texts);
    }

    /**
     * Writes the set to a directory.
     *
     * @param directory an existing directory
     * @return the directory
     * @throws IOException if a file cannot be written
     */
    static Path write(Path directory) throws IOException {
        Ede.writeSet(set(), directory, PREFIX, EdeWriteOptions.DEFAULT);
        return directory;
    }
}
