package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.Apdu;

/** The answer to one confirmed request: an APDU, or ComplexACK parameters, and what to do after sending it. */
record Answer(Apdu apdu, byte[] complexParameters, Runnable after) {

    /** No answer: the outcome of the request is not known (a state store that did not answer in time). */
    static final Answer NONE = new Answer(null, null, null);

    static Answer of(Apdu apdu) {
        return new Answer(apdu, null, null);
    }
}
