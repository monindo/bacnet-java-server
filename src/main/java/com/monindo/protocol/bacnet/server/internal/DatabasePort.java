package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.server.ScCsrSigner;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.server.ScPortChanges;
import com.monindo.protocol.bacnet.server.ScPortStore;
import java.io.IOException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Optional;
import java.util.List;
import javax.security.auth.x500.X500Principal;

/**
 * The Network Port of a BACnet/SC node in an {@link ObjectDatabase}: its four certificate Files, pending changes,
 * certificate signing requests and activation. Everything runs under the database lock.
 */
final class DatabasePort {

    private final ObjectDatabase db;
    /** The Network Port of a BACnet/SC node, {@code null} without one. */
    private final NetworkPortObject port;
    /** Its four certificate Files. */
    private final FileObject[] portFiles = new FileObject[4];
    /** The data of the three writable certificate files when Changes_Pending was last FALSE, or {@code null}. */
    private byte[][] committed;
    /** One certificate signing request at a time: the file must hold the request of the store's newest key. */
    private final Object signing = new Object();

    /** What a write still has to do after the database lock is released. */
    @FunctionalInterface
    interface Deferred {
        void run() throws PropertyException;
    }

    /** Adds the port and its files to the database when the server has a Network Port. */
    DatabasePort(ObjectDatabase db, ServerConfig config) {
        this.db = db;
        ScNetworkPort np = config.sc().networkPort();
        this.port = np == null ? null : create(np);
    }

    void attach(PortSources sources) {
        if (port != null) {
            port.attach(sources);
        }
    }

    /** Whether {@code id} is one of the three writable certificate files. */
    boolean isCertificateFile(ObjectIdentifier id) {
        for (int i = 0; port != null && i < 3; i++) {
            if (port.file(i).equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** A write to a certificate file. The data before the first change is what DISCARD_CHANGES restores. Lock held. */
    long writeCertificate(FileObject file, long start, byte[] data) throws PropertyException {
        if (!port.changesPending() && committed == null) {
            committed = snapshotCertificates();
        }
        long at = file.write(start, data, db.clock.get());
        port.markPending();
        return at;
    }

    private static final String[] FILE_TITLES = {" operational certificate", " issuer certificate 1",
        " issuer certificate 2", " certificate signing request"};

    private NetworkPortObject create(ScNetworkPort np) {
        ObjectIdentifier[] ids = new ObjectIdentifier[4];
        LocalDateTime now = db.clock.get();
        for (int i = 0; i < 4; i++) {
            // File_Type "pem": BACnet4J refuses any other value
            LocalObject.Builder b = LocalObject.file(np.certificateFiles() + i, np.name() + FILE_TITLES[i])
                    .fileType("pem").maxFileSize(Math.min(np.certificateFileSize(), db.maxFileSize));
            if (i == 3 || np.store().isEmpty()) {
                b.readOnly(); // the request is the library's; without a store nothing on the port changes
            }
            LocalObject spec = b.build();
            ids[i] = spec.identifier();
            portFiles[i] = new FileObject(spec, spec.maxFileSize() < 0 ? db.maxFileSize : spec.maxFileSize(), now);
        }
        NetworkPortObject o = new NetworkPortObject(db.config, np, ids, db.clock);
        List<ServedObject> all = new ArrayList<>(List.of(o));
        all.addAll(List.of(portFiles));
        for (ServedObject b : all) {
            if (db.objects.containsKey(b.identifier()) || b.identifier().equals(db.device.identifier())
                    || db.names.containsKey(b.name())) {
                throw new IllegalArgumentException("the Network Port and its files clash with " + b.identifier()
                        + " (instance or name already used)");
            }
            db.objects.put(b.identifier(), b);
            db.names.put(b.name(), b.identifier());
            db.builtIn.add(b.identifier());
        }
        return o;
    }

    /** The write of one property of the Network Port, Command included; the write policy has already run. */
    Deferred write(NetworkPortObject np, PropertyReference ref, BACnetValue value) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!np.isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        if (p.equals(PropertyIdentifier.COMMAND)) {
            ScPortStore store = np.port().store().orElseThrow();
            switch (np.command(value, store.supportsCsr())) {
                case DISCARD -> {
                    np.discard();
                    if (committed != null) {
                        LocalDateTime now = db.clock.get();
                        for (int i = 0; i < 3; i++) {
                            portFiles[i].replace(committed[i], now);
                        }
                        committed = null;
                    }
                }
                case VALIDATE -> np.validate(PortCertificates.validate(portFiles[0].content(),
                        List.of(portFiles[1].content(), portFiles[2].content()), clockMillis()));
                case GENERATE_CSR -> {
                    return () -> generateCsr(store);
                }
            }
            return null;
        }
        if (!np.changesPending() && committed == null) {
            committed = snapshotCertificates();
        }
        np.write(p, value);
        return null;
    }

    private long clockMillis() {
        return db.clock.get().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * GENERATE_CSR_FILE: a request for a new key pair of the store, for the subject of the active certificate. The
     * store and its signer are application code: they run without the database lock.
     */
    private void generateCsr(ScPortStore store) throws PropertyException {
        synchronized (signing) {
            byte[] active = db.locked(() -> portFiles[0].content());
            try {
                ScCsrSigner signer = store.newCsrSigner();
                byte[] pem = Pkcs10.pem(subjectOf(active), signer);
                db.locked(() -> {
                    if (pem.length > portFiles[3].maxSize()) {
                        throw new IOException("the request does not fit the file");
                    }
                    portFiles[3].replace(pem, db.clock.get());
                    return null;
                });
            } catch (IOException | RuntimeException e) {
                throw new PropertyException(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM);
            }
        }
    }

    private X500Principal subjectOf(byte[] active) {
        if (active.length > 0) {
            try {
                for (var c : CertificateFactory.getInstance("X.509")
                        .generateCertificates(new java.io.ByteArrayInputStream(active))) {
                    if (c instanceof X509Certificate x) {
                        return x.getSubjectX500Principal();
                    }
                }
            } catch (java.security.cert.CertificateException e) {
                // an unreadable active certificate: the subject falls back to the device UUID
            }
        }
        // no active certificate: a local matter, but globally unique (12.56.Y26)
        return new X500Principal("CN=" + db.config.sc().secureConnect().deviceUuid());
    }

    /**
     * ACTIVATE_CHANGES or WARMSTART: with changes pending, the snapshot the store receives and Changes_Pending cleared;
     * {@code null} when there is no port, no store or nothing pending.
     */
    ScPortChanges activatePending(ReinitializedState trigger) {
        return db.locked(() -> {
            if (port == null || !port.hasStore() || !port.changesPending()) {
                return null;
            }
            byte[] op = portFiles[0].content();
            List<String> issuers = new ArrayList<>();
            for (int i = 1; i <= 2; i++) {
                byte[] c = portFiles[i].content();
                if (c.length > 0) {
                    issuers.add(new String(c, java.nio.charset.StandardCharsets.US_ASCII));
                }
            }
            committed = null;
            return port.activate(trigger, op.length == 0 ? Optional.empty()
                    : Optional.of(new String(op, java.nio.charset.StandardCharsets.US_ASCII)), issuers);
        });
    }

    /** The store of the port, {@code null} for a read-only port or none. */
    ScPortStore portStore() {
        return port == null ? null : port.port().store().orElse(null);
    }

    /** Loads a certificate file at start from the configured PEM (fail closed on a file that does not fit). */
    void loadCertificateFile(int index, byte[] pem) {
        db.locked(() -> {
            FileObject f = portFiles[index];
            if (pem.length > f.maxSize()) {
                throw new IllegalArgumentException("a certificate file longer than " + f.maxSize() + " octets");
            }
            f.replace(pem, db.clock.get());
            f.clearArchive();
            return null;
        });
    }

    /** Factory defaults: certificate files emptied, pending changes dropped. */
    void wipePort() {
        db.locked(() -> {
            if (port == null) {
                return null;
            }
            LocalDateTime now = db.clock.get();
            for (int i = 0; i < 4; i++) {
                portFiles[i].wipe(now);
            }
            port.discard();
            committed = null;
            return null;
        });
    }

    private byte[][] snapshotCertificates() {
        byte[][] out = new byte[3][];
        for (int i = 0; i < 3; i++) {
            out[i] = portFiles[i].content();
        }
        return out;
    }
}
