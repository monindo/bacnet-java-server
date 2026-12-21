package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ede.EdePoint;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One device of an EDE set, as {@link EdeImport} made it: its identity, its objects, the rows they come from and the
 * report of what was not kept. Give the identity to {@code BACnetNode.Builder.device(int, String)} and each object to
 * {@link BACnetServer#addObject(LocalObject)}. The record is immutable; it installs no policy.
 *
 * @param instance    the device instance, 0 to 4194302
 * @param name        the Object_Name of the Device object, from the Device row of the set; empty when the set has no
 *                    valid Device row for this device: the application then chooses the name
 * @param description the Description of the Device object, from the Device row; empty when there is none
 * @param objects     the objects, in the order of their rows
 * @param points      the row of each object, and of the Device object, by object identifier, in the order of the
 *                    rows: the keyname and the vendor-specific address, which are not BACnet properties, are there
 * @param issues      the rows and columns that were not kept, in the order of the rows, then of the columns
 */
public record EdeDevice(int instance, Optional<String> name, Optional<String> description, List<LocalObject> objects,
                        Map<ObjectIdentifier, EdePoint> points, List<EdeImportIssue> issues) {

    /**
     * Copies the lists and the map, keeping their order.
     *
     * @throws NullPointerException if a component or an element is {@code null}
     */
    public EdeDevice {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        objects = List.copyOf(objects);
        Map<ObjectIdentifier, EdePoint> copy = new LinkedHashMap<>();
        for (Map.Entry<ObjectIdentifier, EdePoint> e : points.entrySet()) {
            copy.put(Objects.requireNonNull(e.getKey(), "object"), Objects.requireNonNull(e.getValue(), "point"));
        }
        points = Collections.unmodifiableMap(copy);
        issues = List.copyOf(issues);
    }
}
