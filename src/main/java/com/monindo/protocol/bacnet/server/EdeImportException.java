package com.monindo.protocol.bacnet.server;

import java.io.Serial;
import java.util.Optional;

/**
 * {@link EdeImport} refused an EDE set: the set exceeds a bound of the {@link EdeImportOptions}, it has no row of the
 * device, or a strict import met a row or a column that the server cannot keep. The message names devices, objects
 * and columns, and never holds text of the set.
 */
public final class EdeImportException extends Exception {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Not serialised: an exception of this library is not meant to cross a process boundary. */
    private final transient EdeImportIssue issue;

    EdeImportException(String message) {
        super(message);
        this.issue = null;
    }

    EdeImportException(EdeImportIssue issue) {
        super("strict import: " + issue);
        this.issue = issue;
    }

    /**
     * The first issue of a strict import.
     *
     * @return the issue; empty when a bound or a missing device refused the set
     */
    public Optional<EdeImportIssue> issue() {
        return Optional.ofNullable(issue);
    }
}
