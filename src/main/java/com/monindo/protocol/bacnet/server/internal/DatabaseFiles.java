package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.FileStreamResult;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.util.Objects;

/**
 * The File objects of an {@link ObjectDatabase}: stream access from the network and the local content API.
 * Everything runs under the database lock.
 */
final class DatabaseFiles {

    private final ObjectDatabase db;

    DatabaseFiles(ObjectDatabase db) {
        this.db = db;
    }

    private FileObject fileLocked(ObjectIdentifier id) throws PropertyException {
        if (!(db.find(id) instanceof FileObject f)) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INCONSISTENT_OBJECT_TYPE);
        }
        return f;
    }

    /**
     * AtomicReadFile, stream access: up to {@code count} octets from {@code start}, no more than
     * {@code limit} (what fits in the answer); end-of-file is set when the data reaches the end of the file.
     */
    FileStreamResult readFile(ObjectIdentifier id, long start, long count, int limit) throws PropertyException {
        return db.locked(() -> {
            FileObject f = fileLocked(id);
            byte[] data = f.read(start, count, limit);
            return new FileStreamResult(start + data.length == f.size(), start, new BACnetValue.OctetString(data));
        });
    }

    /** Checks that {@code id} is a File object (before AtomicWriteFile's policy sees a request for it). */
    void checkFile(ObjectIdentifier id) throws PropertyException {
        db.locked(() -> {
            fileLocked(id);
            return null;
        });
    }

    /** AtomicWriteFile, stream access, after the file-write policy permitted it; returns where the data went. */
    long writeFile(ObjectIdentifier id, long start, byte[] data) throws PropertyException {
        return db.locked(() -> {
            if (!db.networkPort().isCertificateFile(id)) {
                return fileLocked(id).write(start, data, db.clock.get());
            }
            return db.networkPort().writeCertificate(fileLocked(id), start, data);
        });
    }

    private FileObject file(ObjectIdentifier id) {
        ServedObject o = db.objects.get(Objects.requireNonNull(id, "file"));
        if (db.builtIn.contains(id)) {
            throw new IllegalArgumentException(id + " belongs to the Network Port: its content is managed by the server");
        }
        if (!(o instanceof FileObject f)) {
            throw new IllegalArgumentException(id + " is not a File object of this server");
        }
        return f;
    }

    byte[] fileContent(ObjectIdentifier id) {
        return db.locked(() -> {
            return file(id).content();
        });
    }

    void setFileContent(ObjectIdentifier id, byte[] content) {
        Objects.requireNonNull(content, "content");
        db.locked(() -> {
            FileObject f = file(id);
            if (content.length > f.maxSize()) {
                throw new IllegalArgumentException("content longer than " + f.maxSize() + " octets");
            }
            f.replace(content, db.clock.get());
            db.localChange(f, DatabaseState.CONTENT, DatabaseState.ARCHIVE);
            return null;
        });
    }
}
