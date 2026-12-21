package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.ObjectIdentifier;

import java.util.Objects;
import java.util.Optional;

/**
 * A row or a column of an EDE set that {@link EdeImport} could not keep. It names the place and the reason, and never
 * holds text of the set: it is safe to log. The record is immutable.
 *
 * @param deviceInstance the device instance of the row, 0 to 4194302
 * @param object         the object of the row; empty when the issue is about the device as a whole
 * @param column         the column of the EDE file, 1 (keyname) to 17 (notification-class); 0 for the whole row
 * @param reason         why the row or the column was not kept
 */
public record EdeImportIssue(int deviceInstance, Optional<ObjectIdentifier> object, int column, Reason reason) {

    /** Why a row or a column was not kept. */
    public enum Reason {
        /** The server cannot hold an object of this type, or the set does not carry its content: the row is skipped. */
        UNSUPPORTED_TYPE,
        /** The object type does not have the property of this column: the column is not kept. */
        NOT_FOR_THIS_TYPE,
        /** The server cannot follow the column for this object, or the options do not ask for it. */
        NOT_KEPT,
        /** The value is empty, too long or out of range for the property: the column, or the row, is not kept. */
        INVALID_VALUE,
        /** Another object of the device already has this name: the row is skipped. */
        DUPLICATE_NAME,
        /** A multi-state row without state texts: its number of states is unknown, so the row is skipped. */
        NO_STATES
    }

    /**
     * Checks the components.
     *
     * @throws NullPointerException     if {@code object} or {@code reason} is {@code null}
     * @throws IllegalArgumentException if the column is out of range 0 to 17
     */
    public EdeImportIssue {
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(reason, "reason");
        if (column < 0 || column > 17) {
            throw new IllegalArgumentException("column out of range 0..17: " + column);
        }
    }

    /**
     * The issue as one line: the device, the object, the column and the reason, for example
     * {@code device 6001, multi-state-value,2, column 14: NO_STATES}.
     *
     * @return the line
     */
    @Override
    public String toString() {
        return "device " + deviceInstance + object.map(o -> ", " + o).orElse("")
                + (column == 0 ? ", whole row" : ", column " + column) + ": " + reason;
    }
}
