package com.monindo.protocol.bacnet.server;

import java.util.OptionalInt;

/**
 * How {@link EdeImport} turns an EDE set into objects: strict or lenient, its bounds, and the priority of the alarms it
 * makes. The record is immutable; {@link #DEFAULT} is lenient, has the default bounds and makes no alarm.
 *
 * @param strict              {@code true} to refuse the whole set at the first row or column that the server cannot
 *                            keep; {@code false} to skip it and report it in {@link EdeDevice#issues()}
 * @param maxDevices          the most devices in a set that {@link EdeImport#devices EdeImport.devices} accepts, 1 or
 *                            more; default {@value #DEFAULT_MAX_DEVICES}, as many as a virtual network holds by default
 * @param maxObjectsPerDevice the most rows of one device, its Device row excluded, 1 or more; default
 *                            {@value #DEFAULT_MAX_OBJECTS_PER_DEVICE}, the default {@link ServerLimits#maxObjects()}
 * @param eventPriority       the priority (0 to 255) of every transition of the alarms that the import makes from the
 *                            hi-limit, low-limit and notification-class columns; empty: no alarm, and these columns
 *                            are reported as not kept. An alarm needs an acknowledgement; the set carries no priority
 */
public record EdeImportOptions(boolean strict, int maxDevices, int maxObjectsPerDevice, OptionalInt eventPriority) {

    /** Default {@link #maxDevices()}. */
    public static final int DEFAULT_MAX_DEVICES = 1_000;
    /** Default {@link #maxObjectsPerDevice()}. */
    public static final int DEFAULT_MAX_OBJECTS_PER_DEVICE = 10_000;

    /** Lenient, the default bounds, no alarm. */
    public static final EdeImportOptions DEFAULT = new EdeImportOptions(false, DEFAULT_MAX_DEVICES,
            DEFAULT_MAX_OBJECTS_PER_DEVICE, OptionalInt.empty());

    /**
     * Checks the components.
     *
     * @throws NullPointerException     if {@code eventPriority} is {@code null}
     * @throws IllegalArgumentException if a bound is below 1, or the priority is out of range 0 to 255
     */
    public EdeImportOptions {
        if (maxDevices < 1) {
            throw new IllegalArgumentException("maxDevices must be at least 1: " + maxDevices);
        }
        if (maxObjectsPerDevice < 1) {
            throw new IllegalArgumentException("maxObjectsPerDevice must be at least 1: " + maxObjectsPerDevice);
        }
        if (eventPriority.isPresent() && (eventPriority.getAsInt() < 0 || eventPriority.getAsInt() > 255)) {
            throw new IllegalArgumentException("event priority out of range 0..255: " + eventPriority.getAsInt());
        }
    }

    /**
     * These options, strict or lenient.
     *
     * @param value {@code true} to refuse the set at the first issue
     * @return the new options
     */
    public EdeImportOptions withStrict(boolean value) {
        return new EdeImportOptions(value, maxDevices, maxObjectsPerDevice, eventPriority);
    }

    /**
     * These options with other bounds.
     *
     * @param devices          the most devices in a set, 1 or more
     * @param objectsPerDevice the most rows of one device, its Device row excluded, 1 or more
     * @return the new options
     * @throws IllegalArgumentException if a bound is below 1
     */
    public EdeImportOptions withBounds(int devices, int objectsPerDevice) {
        return new EdeImportOptions(strict, devices, objectsPerDevice, eventPriority);
    }

    /**
     * These options with alarms: an analog row with hi-limit, low-limit and notification-class gets the out-of-range
     * algorithm and alarm reporting, at this priority. To send notifications, the server also needs the
     * {@linkplain LocalObject#notificationClass Notification Class object} of the number in the set.
     *
     * @param priority the priority of every transition, 0 to 255 (0 is the highest)
     * @return the new options
     * @throws IllegalArgumentException if the priority is out of range
     */
    public EdeImportOptions withEventPriority(int priority) {
        return new EdeImportOptions(strict, maxDevices, maxObjectsPerDevice, OptionalInt.of(priority));
    }
}
