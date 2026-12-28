package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * A File object with stream access, held in memory and bounded by its maximum size. Its model is taken from the
 * standard: Object_Identifier, Object_Name, Object_Type, Property_List, File_Type,
 * File_Size, Modification_Date, Archive, Read_Only, File_Access_Method and an optional Description. WriteProperty
 * changes two of them: Archive (TRUE once the content changed since the last archive; an archiver writes FALSE), and
 * File_Size, which makes a file that is not read-only shorter. Not thread-safe: the {@link ObjectDatabase} lock guards every access.
 */
final class FileObject implements ServedObject {

    /** BACnetFileAccessMethod stream-access. */
    static final int STREAM_ACCESS = 1;

    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION);

    final LocalObject spec;
    private final int maxSize;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private byte[] content;
    private LocalDateTime modified;
    private boolean archive;

    FileObject(LocalObject spec, int maxSize, LocalDateTime now) {
        this.spec = spec;
        this.maxSize = maxSize;
        this.content = spec.fileContent();
        this.modified = now;
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.FILE_TYPE, PropertyIdentifier.FILE_SIZE, PropertyIdentifier.MODIFICATION_DATE,
                PropertyIdentifier.ARCHIVE, PropertyIdentifier.READ_ONLY, PropertyIdentifier.FILE_ACCESS_METHOD));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.added = new AddedProperties(spec.addedProperties());
        this.properties = added.after(p);
    }

    private FileObject(FileObject o) {
        this.spec = o.spec;
        this.maxSize = o.maxSize;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.content = o.content.clone();
        this.modified = o.modified;
        this.archive = o.archive;
    }

    @Override
    public ServedObject copy() {
        return new FileObject(this);
    }

    /** Puts back a stored content with its modification date; Archive is stored apart. */
    void restore(byte[] data, LocalDateTime when) {
        content = data.clone();
        modified = when;
    }

    @Override
    public ObjectIdentifier identifier() {
        return spec.identifier();
    }

    @Override
    public String name() {
        return spec.name();
    }

    @Override
    public AddedProperties added() {
        return added;
    }

    @Override
    public List<PropertyIdentifier> properties() {
        return properties;
    }

    @Override
    public boolean isOptional(PropertyIdentifier property) {
        return added.contains(property) || OPTIONAL.contains(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return added.isArray(property) || property.equals(PropertyIdentifier.PROPERTY_LIST);
    }

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        if (added.contains(p)) {
            return added.value(p);
        }
        if (p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)) {
            return new BACnetValue.ObjectId(spec.identifier());
        } else if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
            return BACnetValue.CharacterString.of(spec.name());
        } else if (p.equals(PropertyIdentifier.OBJECT_TYPE)) {
            return new BACnetValue.Enumerated(spec.type().value());
        } else if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties);
        } else if (p.equals(PropertyIdentifier.FILE_TYPE)) {
            return BACnetValue.CharacterString.of(spec.fileType());
        } else if (p.equals(PropertyIdentifier.FILE_SIZE)) {
            return new BACnetValue.Unsigned(content.length);
        } else if (p.equals(PropertyIdentifier.MODIFICATION_DATE)) {
            return ServerValues.dateTime(modified);
        } else if (p.equals(PropertyIdentifier.ARCHIVE)) {
            return new BACnetValue.Bool(archive);
        } else if (p.equals(PropertyIdentifier.READ_ONLY)) {
            return new BACnetValue.Bool(spec.readOnly());
        } else if (p.equals(PropertyIdentifier.FILE_ACCESS_METHOD)) {
            return new BACnetValue.Enumerated(STREAM_ACCESS);
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(spec.description().orElseThrow());
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    int size() {
        return content.length;
    }

    int maxSize() {
        return maxSize;
    }

    byte[] content() {
        return content.clone();
    }

    /**
     * Up to {@code count} octets from {@code start} (0..size), no more than {@code limit}.
     *
     * @throws PropertyException services / invalid-file-start-position for a start outside 0..size
     */
    byte[] read(long start, long count, int limit) throws PropertyException {
        if (start < 0 || start > content.length) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_FILE_START_POSITION);
        }
        int n = (int) Math.min(Math.min(count, (long) content.length - start), limit);
        return Arrays.copyOfRange(content, (int) start, (int) start + n);
    }

    /**
     * Writes {@code data} at {@code start} (-1 appends) and returns where it was written. The file grows when the
     * data goes past its end; a start past the end is refused rather than leaving a gap.
     *
     * @throws PropertyException services / file-access-denied for a read-only file, services /
     *                           invalid-file-start-position for a start outside -1..size, services / file-full past
     *                           the maximum size
     */
    long write(long start, byte[] data, LocalDateTime now) throws PropertyException {
        if (spec.readOnly()) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.FILE_ACCESS_DENIED);
        }
        if (start < -1 || start > content.length) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_FILE_START_POSITION);
        }
        long at = start == -1 ? content.length : start;
        long end = at + data.length;
        if (end > maxSize) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.FILE_FULL);
        }
        if (end > content.length) {
            content = Arrays.copyOf(content, (int) end);
        }
        System.arraycopy(data, 0, content, (int) at, data.length);
        modified = now;
        archive = true;
        return at;
    }

    /** Replaces the content (local API); the caller checked the size. */
    void replace(byte[] data, LocalDateTime now) {
        content = data.clone();
        modified = now;
        archive = true;
    }

    /** Loading at start is not a change to archive. */
    void clearArchive() {
        archive = false;
    }

    /** Overwrites the content with zeros before dropping it (the port's certificate files at factory reset). */
    void wipe(LocalDateTime now) {
        Arrays.fill(content, (byte) 0);
        content = new byte[0];
        modified = now;
        archive = false;
    }

    /** Whether the network can write {@code p}: Archive, and File_Size unless the file is read-only. */
    boolean isWritable(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.ARCHIVE) || p.equals(PropertyIdentifier.FILE_SIZE) && !spec.readOnly();
    }

    /**
     * Writes File_Size: the file keeps its first octets, and 0 empties it. A file grows with AtomicWriteFile only.
     *
     * @throws PropertyException property / invalid-data-type for a value that is not an Unsigned; property /
     *                           value-out-of-range above the present size
     */
    void writeSize(BACnetValue value, LocalDateTime now) throws PropertyException {
        long size = ServerValues.unsigned(value);
        if (size > content.length) {
            throw PropertyException.valueOutOfRange();
        }
        if (size < content.length) {
            content = Arrays.copyOf(content, (int) size);
            modified = now;
            archive = true;
        }
    }

    /**
     * Writes Archive.
     *
     * @throws PropertyException property / invalid-data-type for a value that is not a BOOLEAN
     */
    void writeArchive(BACnetValue value) throws PropertyException {
        if (!(value instanceof BACnetValue.Bool b)) {
            throw PropertyException.invalidDatatype();
        }
        archive = b.value();
    }
}
