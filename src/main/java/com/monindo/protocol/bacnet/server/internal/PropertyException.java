package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;

/** A request on the object database refused with an error class and code (answered as Error or inline error). */
final class PropertyException extends Exception {

    private static final long serialVersionUID = 1L;

    private final transient BACnetError error;

    PropertyException(ErrorClass errorClass, ErrorCode errorCode) {
        super(errorClass.name() + "/" + errorCode.name(), null, false, false);
        this.error = new BACnetError(errorClass, errorCode);
    }

    BACnetError error() {
        return error;
    }

    static PropertyException unknownObject() {
        return new PropertyException(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT);
    }

    static PropertyException unknownProperty() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY);
    }

    static PropertyException writeAccessDenied() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED);
    }

    static PropertyException notAnArray() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.PROPERTY_IS_NOT_AN_ARRAY);
    }

    static PropertyException invalidArrayIndex() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.INVALID_ARRAY_INDEX);
    }

    static PropertyException invalidDatatype() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE);
    }

    static PropertyException valueOutOfRange() {
        return new PropertyException(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE);
    }

    /** Refuses a schedule or a calendar with a problem; {@code null} is none. */
    static void check(ScheduleRules.Problem problem) throws PropertyException {
        if (problem != null) {
            throw new PropertyException(ErrorClass.PROPERTY, problem.code());
        }
    }
}
