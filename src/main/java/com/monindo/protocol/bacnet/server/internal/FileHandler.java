package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.apdu.FileCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.FileStreamResult;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.RemoteFileWrite;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import java.time.Instant;
import java.util.function.Consumer;

/**
 * AtomicReadFile and AtomicWriteFile (request workers).
 */
final class FileHandler extends ServiceHandler {

    FileHandler(ServerContext context) {
        super(context);
    }


    private static final BACnetError FILE_ACCESS_DENIED = new BACnetError(ErrorClass.SERVICES,
            ErrorCode.FILE_ACCESS_DENIED);

    private static final BACnetError INVALID_FILE_ACCESS_METHOD = new BACnetError(ErrorClass.SERVICES,
            ErrorCode.INVALID_FILE_ACCESS_METHOD);

    /** Octets of an AtomicReadFile-ACK around the data: end-of-file, tags, the start position, the data header. */
    private static final int FILE_ACK_OVERHEAD = 20;

    /** AtomicReadFile. */
    Answer atomicReadFile(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int invokeId = c.invokeId();
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        return readFile(invokeId, FileCodec.decodeAtomicReadFile(c.parameters(), decodeLimits),
                answerBudget(c), capacity);
    }

    /** AtomicWriteFile. */
    Answer atomicWriteFile(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        return writeFile(source, c, FileCodec.decodeAtomicWriteFile(c.parameters(), decodeLimits));
    }

    /** AtomicReadFile: stream access, no policy (a read, like ReadProperty). */
    private Answer readFile(int invokeId, FileCodec.FileReadRequest req, int budget, int capacity) {
        int service = ServiceChoice.ATOMIC_READ_FILE;
        try {
            if (!(req instanceof FileCodec.FileReadRequest.Stream s)) {
                database.files().checkFile(req.file());
                return error(invokeId, service, INVALID_FILE_ACCESS_METHOD);
            }
            FileStreamResult r = database.files().readFile(s.file(), s.startPosition(), s.count(),
                    Math.max(0, budget - FILE_ACK_OVERHEAD));
            return new Answer(null, FileCodec.encodeAtomicReadFileStreamAck(r, capacity), null);
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
    }

    /** AtomicWriteFile: stream access only; the policy, then the file's checks (read-only, start, size). */
    private Answer writeFile(BACnetAddress source, Apdu.ConfirmedRequest c, FileCodec.FileWriteRequest req) {
        int invokeId = c.invokeId();
        int service = ServiceChoice.ATOMIC_WRITE_FILE;
        if (!(req instanceof FileCodec.FileWriteRequest.Stream s)) {
            return error(invokeId, service, INVALID_FILE_ACCESS_METHOD);
        }
        RemoteFileWrite request = new RemoteFileWrite(Instant.now(), source, s.file(), s.startPosition(), s.data(),
                requester(source));
        String what = "atomic-write-file " + s.file() + " " + s.data().length() + " octets at " + s.startPosition();
        FileWritePolicy policy = config.access().fileWritePolicy();
        String refused = refusal(policy::permits, request, "file-write policy", policy == FileWritePolicy.denyAll(),
                source, request.requester() != null);
        if (refused != null) {
            stats.fileWritesDenied.increment();
            diagnostics.emit(Kind.FILE_WRITE_DENIED, source, what + ": " + refused);
            return error(invokeId, service, FILE_ACCESS_DENIED);
        }
        // The certificate files of the Network Port are not stored: they stay with its own store.
        if (persistence != null && !database.networkPort().isCertificateFile(s.file())) {
            return persistence.execute(source, c, () -> error(invokeId, service, DEVICE_BUSY), tx -> {
                long at;
                try {
                    at = tx.writeFile(s.file(), s.startPosition(), s.data().octets());
                } catch (PropertyException e) {
                    return (committed, late) -> error(invokeId, service, e.error());
                }
                return (committed, late) -> committed ? written(invokeId, request, at, what)
                        : error(invokeId, service, STORE_FAILED);
            });
        }
        long at;
        try {
            at = database.files().writeFile(s.file(), s.startPosition(), s.data().octets());
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
        return written(invokeId, request, at, what);
    }

    private Answer written(int invokeId, RemoteFileWrite request, long at, String what) {
        stats.fileWritesAccepted.increment();
        diagnostics.emit(Kind.FILE_WRITE_ACCEPTED, request.peer(), what);
        Consumer<RemoteFileWrite> listener = config.access().fileWriteListener();
        if (listener != null) {
            RemoteFileWrite done = new RemoteFileWrite(request.time(), request.peer(), request.file(), at,
                    request.data(), request.requester());
            callback(() -> listener.accept(done));
        }
        return new Answer(null, FileCodec.encodeAtomicWriteFileAck(true, at), null);
    }
}
