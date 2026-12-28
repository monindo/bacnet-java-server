package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeSet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Builds the objects of a server from an {@link EdeSet}: a stand-in for a device, a test bench, or the copy of a site
 * from a set that a client collected. {@link #device device} makes one device of the set; {@link #devices devices}
 * makes every device, for virtual devices behind one gateway. The class has no state and is thread-safe.
 *
 * {@snippet class=JavadocSnippetsTest region=ede-import}
 *
 * <h2 id="rows">Rows</h2>
 *
 * <p>An analog, binary or multi-state input, output or value row becomes an object of that type; a row of a
 * proprietary type (128 to 1023) becomes an object with Object_Name and Description only. The Device row (object type
 * 8) gives the {@linkplain EdeDevice#name() name} and the description of the Device object. A row of any other type is
 * skipped: the set does not carry the content of a File, a Trend Log, a Schedule or a Notification Class.
 *
 * <h2 id="columns">Columns</h2>
 *
 * <table class="striped">
 * <caption>Where each column goes</caption>
 * <thead><tr><th scope="col">Column</th><th scope="col">Property</th></tr></thead>
 * <tbody>
 * <tr><th scope="row">object-name, description</th><td>Object_Name (unique in the device), Description; at most
 *     {@value LocalObject#MAX_TEXT} characters</td></tr>
 * <tr><th scope="row">present-value-default</th><td>Relinquish_Default of a commandable object, and so its first
 *     Present_Value; the first Present_Value otherwise. Binary: 0 (inactive) or 1 (active); multi-state: 1 to
 *     Number_Of_States; analog: within Min_Pres_Value and Max_Pres_Value. Without a valid value, the default of the
 *     type: 0.0, inactive or state 1; Min_Pres_Value when the range excludes 0.0</td></tr>
 * <tr><th scope="row">min-, max-present-value</th><td>Min_Pres_Value and Max_Pres_Value of an analog object, when
 *     both are given</td></tr>
 * <tr><th scope="row">settable</th><td>value objects: {@code Y} commandable, empty writable without a priority array,
 *     {@code N} read-only. Outputs are always commandable, inputs read-only</td></tr>
 * <tr><th scope="row">supports COV</th><td>none: every analog, binary and multi-state object accepts COV; a
 *     proprietary object does not</td></tr>
 * <tr><th scope="row">hi-limit, low-limit, notification-class</th><td>with
 *     {@link EdeImportOptions#withEventPriority(int)}, an analog row with the three columns gets the out-of-range
 *     algorithm (deadband 0, both limits on, no time delay) and alarm reporting. The server sends notifications
 *     only when you add the {@linkplain LocalObject#notificationClass Notification Class object}. Without the
 *     option, the columns are not kept</td></tr>
 * <tr><th scope="row">state-text-reference</th><td>binary: Inactive_Text and Active_Text; multi-state:
 *     Number_Of_States, the number of texts, and State_Text. A multi-state row without texts is skipped</td></tr>
 * <tr><th scope="row">unit-code</th><td>Units of an analog object</td></tr>
 * <tr><th scope="row">keyname, vendor-specific-address</th><td>none: they are not BACnet properties. They stay in
 *     {@link EdeDevice#points()}, so that the application can bind its own data to each object</td></tr>
 * </tbody>
 * </table>
 *
 * <h2 id="report">Report, strict import and bounds</h2>
 *
 * <p>A row or a column that the server cannot keep gives an {@link EdeImportIssue} in {@link EdeDevice#issues()}:
 * the row is skipped, or the column is not kept. A strict import ({@link EdeImportOptions#withStrict(boolean)}) throws
 * {@link EdeImportException} at the first issue instead, and returns nothing. The bounds of the
 * {@link EdeImportOptions} are checked on the whole set before any object is built. Neither the issues nor the
 * exception hold text of the set.
 *
 * <p>An import installs no policy: writes and the other changes from the network stay refused until the application
 * gives the server a {@link WritePolicy}. {@link BACnetServer#addObject(LocalObject)} can still refuse an object whose
 * name the server uses for an object of its own, such as a Network Port.
 */
public final class EdeImport {

    private static final int OBJECT_NAME = 3;
    private static final int OBJECT_TYPE = 4;
    private static final int OBJECT_INSTANCE = 5;
    private static final int DESCRIPTION = 6;
    private static final int DEFAULT = 7;
    private static final int MIN = 8;
    private static final int MAX = 9;
    private static final int SETTABLE = 10;
    private static final int COV = 11;
    private static final int HIGH_LIMIT = 12;
    private static final int LOW_LIMIT = 13;
    private static final int STATE_TEXTS = 14;
    private static final int UNITS = 15;
    private static final int NOTIFICATION_CLASS = 17;
    /** The longest Object_Name and Description of a Device object. */
    private static final int MAX_DEVICE_TEXT = 255;

    private EdeImport() {
    }

    /**
     * Makes one device of a set: its identity, its objects and the report.
     *
     * @param set            the set, as
     *                       {@link Ede#readSet(java.nio.file.Path, String, com.monindo.protocol.bacnet.ede.EdeReadOptions)
     *                       Ede.readSet} read it
     * @param deviceInstance the device, 0 to 4194302
     * @param options        strict or lenient, the bounds and the alarms
     * @return the device; {@link EdeDevice#issues()} lists what was not kept
     * @throws EdeImportException       if the set has no row of this device, if the device has more rows than
     *                                  {@link EdeImportOptions#maxObjectsPerDevice()}, or, for a strict import, at the
     *                                  first row or column that cannot be kept
     * @throws IllegalArgumentException if the device instance is out of range
     */
    public static EdeDevice device(EdeSet set, int deviceInstance, EdeImportOptions options)
            throws EdeImportException {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(options, "options");
        if (deviceInstance < 0 || deviceInstance >= ObjectIdentifier.MAX_INSTANCE) {
            throw new IllegalArgumentException("device instance out of range 0..4194302: " + deviceInstance);
        }
        List<EdePoint> rows = byDevice(set).get(deviceInstance);
        if (rows == null) {
            throw new EdeImportException("the set has no row of device " + deviceInstance);
        }
        checkObjects(deviceInstance, rows, options);
        return build(set, deviceInstance, rows, options);
    }

    /**
     * Makes every device of a set, for virtual devices behind one gateway. All the bounds are checked before the
     * first object is built.
     *
     * @param set     the set, as
     *                {@link Ede#readSet(java.nio.file.Path, String, com.monindo.protocol.bacnet.ede.EdeReadOptions)
     *                Ede.readSet} read it
     * @param options strict or lenient, the bounds and the alarms
     * @return one device for each device instance of the set, in the order of their first row
     * @throws EdeImportException if the set has more devices than {@link EdeImportOptions#maxDevices()}, if a device
     *                            has more rows than {@link EdeImportOptions#maxObjectsPerDevice()}, or, for a strict
     *                            import, at the first row or column that cannot be kept
     */
    public static List<EdeDevice> devices(EdeSet set, EdeImportOptions options) throws EdeImportException {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(options, "options");
        Map<Integer, List<EdePoint>> devices = byDevice(set);
        if (devices.size() > options.maxDevices()) {
            throw new EdeImportException("the set has " + devices.size() + " devices, more than the "
                    + options.maxDevices() + " of maxDevices");
        }
        for (Map.Entry<Integer, List<EdePoint>> e : devices.entrySet()) {
            checkObjects(e.getKey(), e.getValue(), options);
        }
        List<EdeDevice> result = new ArrayList<>(devices.size());
        for (Map.Entry<Integer, List<EdePoint>> e : devices.entrySet()) {
            result.add(build(set, e.getKey(), e.getValue(), options));
        }
        return List.copyOf(result);
    }

    private static Map<Integer, List<EdePoint>> byDevice(EdeSet set) {
        Map<Integer, List<EdePoint>> devices = new LinkedHashMap<>();
        for (EdePoint p : set.document().points()) {
            devices.computeIfAbsent(p.deviceInstance(), k -> new ArrayList<>()).add(p);
        }
        return devices;
    }

    private static void checkObjects(int device, List<EdePoint> rows, EdeImportOptions options)
            throws EdeImportException {
        long objects = rows.stream().filter(p -> !p.object().type().equals(ObjectType.DEVICE)).count();
        if (objects > options.maxObjectsPerDevice()) {
            throw new EdeImportException("device " + device + " has " + objects + " rows, more than the "
                    + options.maxObjectsPerDevice() + " of maxObjectsPerDevice");
        }
    }

    private static EdeDevice build(EdeSet set, int device, List<EdePoint> rows, EdeImportOptions options)
            throws EdeImportException {
        List<List<EdeImportIssue>> perRow = new ArrayList<>(Collections.nCopies(rows.size(), List.of()));
        Map<ObjectIdentifier, EdePoint> points = new LinkedHashMap<>();
        List<LocalObject> objects = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Optional<String> name = Optional.empty();
        Optional<String> description = Optional.empty();
        // The Device row first: its name counts among the names of the device, wherever the row is.
        boolean deviceRow = false;
        for (int i = 0; i < rows.size(); i++) {
            EdePoint p = rows.get(i);
            if (!p.object().type().equals(ObjectType.DEVICE)) {
                continue;
            }
            Row r = new Row(device, p);
            if (p.object().instance() != device) {
                r.skip(OBJECT_INSTANCE, EdeImportIssue.Reason.INVALID_VALUE);
            } else if (deviceRow) {
                r.skip(0, EdeImportIssue.Reason.INVALID_VALUE);
            } else {
                deviceRow = true;
                points.put(p.object(), p);
                if (p.objectName().isEmpty() || p.objectName().length() > MAX_DEVICE_TEXT) {
                    r.issue(OBJECT_NAME, EdeImportIssue.Reason.INVALID_VALUE);
                } else {
                    name = Optional.of(p.objectName());
                    names.add(p.objectName());
                }
                if (p.description().isPresent() && p.description().get().length() > MAX_DEVICE_TEXT) {
                    r.issue(DESCRIPTION, EdeImportIssue.Reason.INVALID_VALUE);
                } else {
                    description = p.description();
                }
                // Settable and supports COV of a Device row are N in the template: nothing to keep.
                r.notKept(DEFAULT, p.presentValueDefault().isPresent());
                r.notKept(MIN, p.minPresentValue().isPresent());
                r.notKept(MAX, p.maxPresentValue().isPresent());
                r.notKept(HIGH_LIMIT, p.highLimit().isPresent());
                r.notKept(LOW_LIMIT, p.lowLimit().isPresent());
                r.notKept(STATE_TEXTS, p.stateTextReference().isPresent());
                r.notKept(UNITS, p.unitCode().isPresent());
                r.notKept(NOTIFICATION_CLASS, p.notificationClass().isPresent());
            }
            perRow.set(i, r.issues());
        }
        for (int i = 0; i < rows.size(); i++) {
            EdePoint p = rows.get(i);
            if (p.object().type().equals(ObjectType.DEVICE)) {
                continue;
            }
            Row r = new Row(device, p);
            LocalObject o = object(set, p, r, names, options);
            if (o != null) {
                objects.add(o);
                points.put(p.object(), p);
                names.add(p.objectName());
            }
            perRow.set(i, r.issues());
        }
        List<EdeImportIssue> issues = perRow.stream().flatMap(List::stream).toList();
        if (options.strict() && !issues.isEmpty()) {
            throw new EdeImportException(issues.get(0));
        }
        return new EdeDevice(device, name, description, objects, points, issues);
    }

    /** The object of one row, or {@code null} when the row is skipped. */
    private static LocalObject object(EdeSet set, EdePoint p, Row r, Set<String> names, EdeImportOptions options) {
        ObjectType type = p.object().type();
        int instance = p.object().instance();
        boolean proprietary = type.value() >= LocalObject.FIRST_PROPRIETARY_TYPE;
        if (!LocalObject.isPoint(type) && !proprietary) {
            r.skip(OBJECT_TYPE, EdeImportIssue.Reason.UNSUPPORTED_TYPE);
            return null;
        }
        String name = p.objectName();
        if (name.isEmpty() || name.length() > LocalObject.MAX_TEXT) {
            r.skip(OBJECT_NAME, EdeImportIssue.Reason.INVALID_VALUE);
            return null;
        }
        if (names.contains(name)) {
            r.skip(OBJECT_NAME, EdeImportIssue.Reason.DUPLICATE_NAME);
            return null;
        }
        LocalObject.Builder b;
        List<String> states = List.of();
        if (proprietary) {
            b = LocalObject.proprietary(type, instance, name);
        } else if (LocalObject.isMultiState(type)) {
            Optional<List<String>> texts = set.stateTexts(p);
            if (texts.isEmpty() || texts.get().isEmpty()) {
                r.skip(STATE_TEXTS, EdeImportIssue.Reason.NO_STATES);
                return null;
            }
            states = texts.get();
            if (states.size() > LocalObject.MAX_STATES) {
                r.skip(STATE_TEXTS, EdeImportIssue.Reason.INVALID_VALUE);
                return null;
            }
            b = multiState(type, instance, name, states.size());
        } else {
            b = point(type, instance, name);
        }
        if (p.description().isPresent()) {
            if (p.description().get().length() > LocalObject.MAX_TEXT) {
                r.issue(DESCRIPTION, EdeImportIssue.Reason.INVALID_VALUE);
            } else {
                b.description(p.description().get());
            }
        }
        if (proprietary) {
            proprietaryColumns(p, r);
            return b.build();
        }
        boolean analog = LocalObject.isAnalog(type);
        boolean commandable = access(p, r, b, type);
        Range range = analog ? range(p, r, b) : null;
        if (!analog) {
            r.notForType(MIN, p.minPresentValue().isPresent());
            r.notForType(MAX, p.maxPresentValue().isPresent());
        }
        r.notKept(COV, p.supportsCov().filter(c -> !c).isPresent());
        limits(p, r, b, analog, options);
        texts(set, p, r, b, type, states);
        if (analog) {
            p.unitCode().ifPresent(b::units);
        } else {
            r.notForType(UNITS, p.unitCode().isPresent());
        }
        BACnetValue first = presentValue(p, r, type, states.size(), range);
        if (first == null && range != null && (range.min() > 0 || range.max() < 0)) {
            first = new BACnetValue.Real(range.min());   // the default of the type, 0, is outside the range
        }
        if (first != null) {
            if (commandable) {
                b.relinquishDefault(first);
            }
            b.presentValue(first);
        }
        return b.build();
    }

    private static LocalObject.Builder point(ObjectType type, int instance, String name) {
        if (type.equals(ObjectType.ANALOG_INPUT)) {
            return LocalObject.analogInput(instance, name);
        } else if (type.equals(ObjectType.ANALOG_OUTPUT)) {
            return LocalObject.analogOutput(instance, name);
        } else if (type.equals(ObjectType.ANALOG_VALUE)) {
            return LocalObject.analogValue(instance, name);
        } else if (type.equals(ObjectType.BINARY_INPUT)) {
            return LocalObject.binaryInput(instance, name);
        } else if (type.equals(ObjectType.BINARY_OUTPUT)) {
            return LocalObject.binaryOutput(instance, name);
        }
        return LocalObject.binaryValue(instance, name);
    }

    private static LocalObject.Builder multiState(ObjectType type, int instance, String name, int states) {
        if (type.equals(ObjectType.MULTI_STATE_INPUT)) {
            return LocalObject.multiStateInput(instance, name, states);
        } else if (type.equals(ObjectType.MULTI_STATE_OUTPUT)) {
            return LocalObject.multiStateOutput(instance, name, states);
        }
        return LocalObject.multiStateValue(instance, name, states);
    }

    private static void proprietaryColumns(EdePoint p, Row r) {
        r.notForType(DEFAULT, p.presentValueDefault().isPresent());
        r.notForType(MIN, p.minPresentValue().isPresent());
        r.notForType(MAX, p.maxPresentValue().isPresent());
        r.notKept(SETTABLE, p.settable().filter(s -> s).isPresent());
        r.notKept(COV, p.supportsCov().filter(c -> c).isPresent());
        r.notForType(HIGH_LIMIT, p.highLimit().isPresent());
        r.notForType(LOW_LIMIT, p.lowLimit().isPresent());
        r.notForType(STATE_TEXTS, p.stateTextReference().isPresent());
        r.notForType(UNITS, p.unitCode().isPresent());
        r.notForType(NOTIFICATION_CLASS, p.notificationClass().isPresent());
    }

    /** Sets the access of Present_Value from settable; returns whether the object is commandable. */
    private static boolean access(EdePoint p, Row r, LocalObject.Builder b, ObjectType type) {
        Optional<Boolean> settable = p.settable();
        if (isInput(type)) {
            r.notKept(SETTABLE, settable.filter(s -> s).isPresent());
            return false;
        }
        if (isOutput(type)) {
            r.notKept(SETTABLE, settable.filter(s -> !s).isPresent());
            return true;
        }
        if (settable.isEmpty()) {
            b.writable();
            return false;
        }
        if (settable.get()) {
            b.commandable();
            return true;
        }
        return false;
    }

    private record Range(float min, float max) {
    }

    private static Range range(EdePoint p, Row r, LocalObject.Builder b) {
        Optional<Double> min = p.minPresentValue();
        Optional<Double> max = p.maxPresentValue();
        if (min.isPresent() != max.isPresent()) {
            r.notKept(MIN, min.isPresent());
            r.notKept(MAX, max.isPresent());
            return null;
        }
        if (min.isEmpty()) {
            return null;
        }
        if (!isFloat(min.get()) || !isFloat(max.get()) || min.get() > max.get()) {
            r.issue(MIN, EdeImportIssue.Reason.INVALID_VALUE);
            return null;
        }
        Range range = new Range(min.get().floatValue(), max.get().floatValue());
        b.range(range.min(), range.max());
        return range;
    }

    private static void limits(EdePoint p, Row r, LocalObject.Builder b, boolean analog, EdeImportOptions options) {
        boolean high = p.highLimit().isPresent();
        boolean low = p.lowLimit().isPresent();
        boolean nc = p.notificationClass().isPresent();
        if (!analog) {
            r.notForType(HIGH_LIMIT, high);
            r.notForType(LOW_LIMIT, low);
            r.notKept(NOTIFICATION_CLASS, nc);
            return;
        }
        if (!(high && low && nc) || options.eventPriority().isEmpty()) {
            r.notKept(HIGH_LIMIT, high);
            r.notKept(LOW_LIMIT, low);
            r.notKept(NOTIFICATION_CLASS, nc);
            return;
        }
        double hi = p.highLimit().get();
        double lo = p.lowLimit().get();
        if (!isFloat(hi) || !isFloat(lo) || lo > hi) {
            r.issue(HIGH_LIMIT, EdeImportIssue.Reason.INVALID_VALUE);
            return;
        }
        b.outOfRange(new LocalObject.OutOfRange((float) hi, (float) lo, 0f, true, true, 0));
        b.eventReporting(LocalObject.EventReporting.alarm(p.notificationClass().getAsInt(), EventType.OUT_OF_RANGE,
                options.eventPriority().getAsInt()));
    }

    private static void texts(EdeSet set, EdePoint p, Row r, LocalObject.Builder b, ObjectType type,
                              List<String> states) {
        if (LocalObject.isMultiState(type)) {
            if (states.stream().allMatch(s -> s.length() <= LocalObject.MAX_TEXT)) {
                b.stateText(states);
            } else {
                r.issue(STATE_TEXTS, EdeImportIssue.Reason.INVALID_VALUE);
            }
        } else if (LocalObject.isBinary(type)) {
            Optional<List<String>> texts = set.stateTexts(p);
            if (texts.isPresent()) {
                List<String> t = texts.get();
                if (t.get(0).length() <= LocalObject.MAX_TEXT && t.get(1).length() <= LocalObject.MAX_TEXT) {
                    b.texts(t.get(1), t.get(0));
                } else {
                    r.issue(STATE_TEXTS, EdeImportIssue.Reason.INVALID_VALUE);
                }
            }
        } else {
            r.notForType(STATE_TEXTS, p.stateTextReference().isPresent());
        }
    }

    /** The first Present_Value from present-value-default, or {@code null} for the default of the type. */
    private static BACnetValue presentValue(EdePoint p, Row r, ObjectType type, int states, Range range) {
        if (p.presentValueDefault().isEmpty()) {
            return null;
        }
        double v = p.presentValueDefault().get();
        if (LocalObject.isAnalog(type)) {
            if (isFloat(v) && (range == null || v >= range.min() && v <= range.max())) {
                return new BACnetValue.Real((float) v);
            }
        } else if (LocalObject.isBinary(type)) {
            // abs: a written -0 is 0 as well.
            if (Double.compare(Math.abs(v), 0.0) == 0 || Double.compare(v, 1.0) == 0) {
                return new BACnetValue.Enumerated((int) v);
            }
        } else if (Double.compare(Math.rint(v), v) == 0 && v >= 1 && v <= states) {
            return new BACnetValue.Unsigned((long) v);
        }
        r.issue(DEFAULT, EdeImportIssue.Reason.INVALID_VALUE);
        return null;
    }

    /**
     * Whether a REAL holds the number: finite once rounded to a float. Float.MAX_VALUE written as text reads back a
     * little above it, and still rounds to it.
     */
    private static boolean isFloat(double v) {
        return Double.isFinite(v) && Float.isFinite((float) v);
    }

    private static boolean isInput(ObjectType t) {
        return t.equals(ObjectType.ANALOG_INPUT) || t.equals(ObjectType.BINARY_INPUT)
                || t.equals(ObjectType.MULTI_STATE_INPUT);
    }

    private static boolean isOutput(ObjectType t) {
        return t.equals(ObjectType.ANALOG_OUTPUT) || t.equals(ObjectType.BINARY_OUTPUT)
                || t.equals(ObjectType.MULTI_STATE_OUTPUT);
    }

    /** The issues of one row: in the order of the columns, or one issue when the row is skipped. */
    private static final class Row {
        private final int device;
        private final EdePoint point;
        private final List<EdeImportIssue> issues = new ArrayList<>();
        private EdeImportIssue skipped;

        Row(int device, EdePoint point) {
            this.device = device;
            this.point = point;
        }

        void issue(int column, EdeImportIssue.Reason reason) {
            issues.add(new EdeImportIssue(device, Optional.of(point.object()), column, reason));
        }

        void skip(int column, EdeImportIssue.Reason reason) {
            skipped = new EdeImportIssue(device, Optional.of(point.object()), column, reason);
        }

        void notKept(int column, boolean present) {
            if (present) {
                issue(column, EdeImportIssue.Reason.NOT_KEPT);
            }
        }

        void notForType(int column, boolean present) {
            if (present) {
                issue(column, EdeImportIssue.Reason.NOT_FOR_THIS_TYPE);
            }
        }

        List<EdeImportIssue> issues() {
            if (skipped != null) {
                return List.of(skipped);
            }
            issues.sort(Comparator.comparingInt(EdeImportIssue::column));
            return issues;
        }
    }
}
