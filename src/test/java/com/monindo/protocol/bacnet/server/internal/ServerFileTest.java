package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.FileCodec;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.FileStreamResult;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteFileWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** File objects, AtomicReadFile and AtomicWriteFile against the library's server (REQ-FILE-001, SEC-SRV-010). */
@Timeout(30)
class ServerFileTest {

    static final ObjectIdentifier FILE1 = ObjectIdentifier.of(ObjectType.FILE, 1);
    static final ObjectIdentifier FILE2 = ObjectIdentifier.of(ObjectType.FILE, 2);
    private static final byte[] CONTENT = "line one\nline two\n".getBytes(StandardCharsets.US_ASCII);

    private static void files(BACnetServer s) {
        s.addObject(LocalObject.file(1, "Config").fileType("text/plain").content(CONTENT).maxFileSize(64)
                .description("Configuration").build());
        s.addObject(LocalObject.file(2, "Firmware").readOnly().content(new byte[2_000]).build());
    }

    private static LoopbackPair start(Consumer<BACnetServer.Builder> custom) throws Exception {
        return LoopbackPair.start(custom, ServerFileTest::files);
    }

    @Test
    @Requirement({"REQ-FILE-001", "REQ-FILE-002", "REQ-OBJ-FILE"})
    void fileObjectsAreReadWithAtomicReadFileAndDescribeThemselves() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            FileStreamResult r = await(p.client.atomicReadFile(ServerLoopbackTest.DEVICE, FILE1, 0, 100));
            assertThat(r.endOfFile()).isTrue();
            assertThat(r.startPosition()).isZero();
            assertThat(r.data().octets()).isEqualTo(CONTENT);
            FileStreamResult part = await(p.client.atomicReadFile(ServerLoopbackTest.DEVICE, FILE1, 5, 3));
            assertThat(new String(part.data().octets(), StandardCharsets.US_ASCII)).isEqualTo("one");
            assertThat(part.endOfFile()).isFalse();
            FileStreamResult atEnd = await(p.client.atomicReadFile(ServerLoopbackTest.DEVICE, FILE1,
                    CONTENT.length, 10));
            assertThat(atEnd.data().octets()).isEmpty();
            assertThat(atEnd.endOfFile()).isTrue();

            assertThat(read(p, FILE1, PropertyIdentifier.FILE_SIZE)).isEqualTo(new BACnetValue.Unsigned(
                    CONTENT.length));
            assertThat(read(p, FILE1, PropertyIdentifier.FILE_TYPE))
                    .isEqualTo(BACnetValue.CharacterString.of("text/plain"));
            assertThat(read(p, FILE1, PropertyIdentifier.READ_ONLY)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, FILE2, PropertyIdentifier.READ_ONLY)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, FILE1, PropertyIdentifier.FILE_ACCESS_METHOD))
                    .isEqualTo(new BACnetValue.Enumerated(FileObject.STREAM_ACCESS));
            assertThat(read(p, FILE1, PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, FILE1, PropertyIdentifier.MODIFICATION_DATE))
                    .isInstanceOf(BACnetValue.ValueList.class);
            assertThat(read(p, FILE1, PropertyIdentifier.DESCRIPTION))
                    .isEqualTo(BACnetValue.CharacterString.of("Configuration"));
            assertThat(read(p, FILE1, PropertyIdentifier.OBJECT_TYPE))
                    .isEqualTo(new BACnetValue.Enumerated(ObjectType.FILE.value()));
            assertThat(read(p, FILE2, PropertyIdentifier.PROPERTY_LIST)).isInstanceOf(BACnetValue.ValueList.class);
            assertThat(errorOf(p.client.readProperty(ServerLoopbackTest.DEVICE, FILE2,
                    PropertyReference.of(PropertyIdentifier.DESCRIPTION))))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY));
        }
    }

    private static BACnetError rawError(LoopbackPair p, int invokeId, int service, byte[] params)
            throws Exception {
        Apdu a = p.raw(invokeId, service, params);
        assertThat(a).isInstanceOf(Apdu.Error.class);
        return ErrorCodec.decodeError(service, ((Apdu.Error) a).parameters(), DecodeLimits.DEFAULT).error();
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, o, PropertyReference.of(id)));
    }

    @Test
    @Requirement({"REQ-FILE-001", "REQ-FILE-003", "REQ-FILE-006", "REQ-FILE-009", "REQ-FILE-011"})
    void atomicReadFileErrors() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            assertThat(errorOf(p.client.atomicReadFile(ServerLoopbackTest.DEVICE, FILE1, CONTENT.length + 1L, 1)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_FILE_START_POSITION));
            assertThat(errorOf(p.client.atomicReadFileRecords(ServerLoopbackTest.DEVICE, FILE1, 0, 1)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_FILE_ACCESS_METHOD));
            // The client only sends file requests for File objects: these go raw.
            BACnetError inconsistent = new BACnetError(ErrorClass.SERVICES, ErrorCode.INCONSISTENT_OBJECT_TYPE);
            assertThat(rawError(p, 1, ServiceChoice.ATOMIC_READ_FILE,
                    FileCodec.encodeAtomicReadFileStream(ServerLoopbackTest.AI1, 0, 1, 64)))
                    .isEqualTo(inconsistent);
            assertThat(rawError(p, 2, ServiceChoice.ATOMIC_READ_FILE,
                    FileCodec.encodeAtomicReadFileRecords(ServerLoopbackTest.AI1, 0, 1, 64)))
                    .isEqualTo(inconsistent);
            assertThat(errorOf(p.client.atomicReadFile(ServerLoopbackTest.DEVICE,
                    ObjectIdentifier.of(ObjectType.FILE, 99), 0, 1)).errorClass()).isNotNull();
        }
    }

    @Test
    @Requirement({"REQ-FILE-001", "REQ-SEG-005"})
    void aLongReadIsCutToWhatTheRequesterCanReceive() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            // Max-APDU 50 octets, no segmentation: the data is cut, end-of-file is false.
            Apdu a = p.raw(1, ServiceChoice.ATOMIC_READ_FILE,
                    FileCodec.encodeAtomicReadFileStream(FILE2, 0, 1_000, 64), false, 0, 0);
            assertThat(a).isInstanceOf(Apdu.ComplexAck.class);
            byte[] params = ((Apdu.ComplexAck) a).parameters();
            assertThat(params.length).isLessThanOrEqualTo(50 - 3);
            FileStreamResult r = FileCodec.decodeAtomicReadFileStreamAck(params, DecodeLimits.DEFAULT);
            assertThat(r.endOfFile()).isFalse();
            assertThat(r.data().length()).isPositive().isLessThan(50);

            // With segments accepted the whole 2000 octets come back.
            FileStreamResult whole = await(p.client.atomicReadFile(ServerLoopbackTest.DEVICE, FILE2, 0, 5_000));
            assertThat(whole.data().length()).isEqualTo(2_000);
            assertThat(whole.endOfFile()).isTrue();

            assertThat(p.raw(2, ServiceChoice.ATOMIC_READ_FILE, new byte[] {0x09}))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(3, ServiceChoice.ATOMIC_WRITE_FILE, new byte[] {0x09}))
                    .isInstanceOf(Apdu.Reject.class);
        }
    }

    @Test
    @Requirement("SEC-SRV-010")
    void fileWritesAreDeniedByDefault() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BACnetError denied = new BACnetError(ErrorClass.SERVICES, ErrorCode.FILE_ACCESS_DENIED);
            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE1, 0, new byte[] {1})))
                    .isEqualTo(denied);
            // The policy runs before the model: a non-File object gets the same refusal.
            assertThat(rawError(p, 1, ServiceChoice.ATOMIC_WRITE_FILE, FileCodec.encodeAtomicWriteFileStream(
                    ServerLoopbackTest.AI1, 0, new BACnetValue.OctetString(new byte[] {1}), 64))).isEqualTo(denied);
            assertThat(p.server.fileContent(FILE1)).isEqualTo(CONTENT);
            assertThat(p.server.statistics().fileWritesDenied()).isEqualTo(2);
            assertThat(p.server.statistics().fileWritesAccepted()).isZero();
            p.awaitEvent(DiagnosticEvent.Kind.FILE_WRITE_DENIED);
        }
    }

    @Test
    @Requirement({"REQ-FILE-001", "REQ-FILE-004", "REQ-FILE-005", "REQ-FILE-006", "REQ-FILE-010"})
    void permittedWritesChangeTheFile() throws Exception {
        List<RemoteFileWrite> seen = new CopyOnWriteArrayList<>();
        try (LoopbackPair p = start(b -> b.fileWritePolicy(FileWritePolicy.allowAll()).fileWriteListener(seen::add))) {
            assertThat(await(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE1, 0,
                    "LINE".getBytes(StandardCharsets.US_ASCII)))).isZero();
            // -1 appends: the answer gives where the data went.
            assertThat(await(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE1, -1,
                    "end\n".getBytes(StandardCharsets.US_ASCII)))).isEqualTo(CONTENT.length);
            assertThat(new String(p.server.fileContent(FILE1), StandardCharsets.US_ASCII))
                    .isEqualTo("LINE one\nline two\nend\n");
            assertThat(read(p, FILE1, PropertyIdentifier.FILE_SIZE))
                    .isEqualTo(new BACnetValue.Unsigned(CONTENT.length + 4L));

            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE1, 100, new byte[] {1})))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_FILE_START_POSITION));
            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE1, 0, new byte[65])))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.FILE_FULL));
            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE2, 0, new byte[] {1})))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.FILE_ACCESS_DENIED));
            assertThat(errorOf(p.client.atomicWriteFileRecords(ServerLoopbackTest.DEVICE, FILE1, 0,
                    List.of(new byte[] {1})))).isEqualTo(new BACnetError(ErrorClass.SERVICES,
                    ErrorCode.INVALID_FILE_ACCESS_METHOD));
            assertThat(rawError(p, 1, ServiceChoice.ATOMIC_WRITE_FILE, FileCodec.encodeAtomicWriteFileStream(
                    ServerLoopbackTest.AI1, 0, new BACnetValue.OctetString(new byte[] {1}), 64))).isEqualTo(new BACnetError(ErrorClass.SERVICES,
                    ErrorCode.INCONSISTENT_OBJECT_TYPE));
            assertThat(p.server.statistics().fileWritesAccepted()).isEqualTo(2);
            p.awaitEvent(DiagnosticEvent.Kind.FILE_WRITE_ACCEPTED);
            for (int i = 0; i < 100 && seen.size() < 2; i++) {
                Thread.sleep(20);
            }
            assertThat(seen).hasSize(2);
            assertThat(seen.getLast().startPosition()).isEqualTo(CONTENT.length);
            assertThat(seen.getLast().file()).isEqualTo(FILE1);
        }
    }

    @Test
    @Requirement({"REQ-BR-018", "REQ-FILE-004"})
    void aWriteOfFileSizeMakesTheFileShorter() throws Exception {
        List<RemoteFileWrite> seen = new CopyOnWriteArrayList<>();
        try (LoopbackPair p = start(b -> b.writePolicy(WritePolicy.allowAll()).fileWritePolicy(FileWritePolicy.allowAll())
                .fileWriteListener(seen::add))) {
            await(size(p, FILE1, new BACnetValue.Unsigned(CONTENT.length)));
            assertThat(read(p, FILE1, PropertyIdentifier.ARCHIVE)).as("nothing changed")
                    .isEqualTo(new BACnetValue.Bool(false));
            await(size(p, FILE1, new BACnetValue.Unsigned(4)));
            assertThat(p.server.fileContent(FILE1)).isEqualTo("line".getBytes(StandardCharsets.US_ASCII));
            assertThat(read(p, FILE1, PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(true));
            await(size(p, FILE1, new BACnetValue.Unsigned(0)));
            assertThat(p.server.fileContent(FILE1)).isEmpty();
            assertThat(errorOf(size(p, FILE1, new BACnetValue.Unsigned(1)))).as("only a file write makes it longer")
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(errorOf(size(p, FILE1, new BACnetValue.Bool(false))))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE));
            assertThat(errorOf(size(p, FILE2, new BACnetValue.Unsigned(0)))).as("a read-only file")
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
            for (int i = 0; i < 100 && seen.size() < 3; i++) {
                Thread.sleep(20);
            }
            assertThat(seen).extracting(RemoteFileWrite::startPosition).containsExactly((long) CONTENT.length, 4L, 0L);
            assertThat(seen).allMatch(w -> w.data().length() == 0 && w.file().equals(FILE1));
        }
    }

    @Test
    @Requirement({"REQ-BR-018", "SEC-SRV-010"})
    void aShorterFileNeedsBothPolicies() throws Exception {
        BACnetError denied = new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
        try (LoopbackPair p = start(b -> b.writePolicy(WritePolicy.allowAll()))) {
            assertThat(errorOf(size(p, FILE1, new BACnetValue.Unsigned(0)))).isEqualTo(denied);
            assertThat(p.server.fileContent(FILE1)).isEqualTo(CONTENT);
            assertThat(p.server.statistics().writesDenied()).isEqualTo(1);
        }
        try (LoopbackPair p = start(b -> b.fileWritePolicy(FileWritePolicy.allowAll()))) {
            assertThat(errorOf(size(p, FILE1, new BACnetValue.Unsigned(0)))).isEqualTo(denied);
            assertThat(p.server.fileContent(FILE1)).isEqualTo(CONTENT);
        }
    }

    private static java.util.concurrent.CompletionStage<Void> size(LoopbackPair p, ObjectIdentifier file,
            BACnetValue value) {
        return p.client.writeProperty(ServerLoopbackTest.DEVICE, file, PropertyReference.of(PropertyIdentifier.FILE_SIZE),
                value);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void fileSizesAreBoundedAndTheLocalApiIsChecked() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxFileSize(4_096).build()))) {
            assertThatThrownBy(() -> p.server.addObject(LocalObject.file(3, "Too big").maxFileSize(4_097).build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.addObject(LocalObject.file(3, "Too much").content(new byte[4_097])
                    .build())).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.setFileContent(FILE1, new byte[65]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.setFileContent(ServerLoopbackTest.AI1, new byte[1]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.fileContent(ServerLoopbackTest.AI1))
                    .isInstanceOf(IllegalArgumentException.class);
            byte[] replaced = new byte[] {9, 8, 7};
            p.server.setFileContent(FILE1, replaced);
            replaced[0] = 0;
            assertThat(p.server.fileContent(FILE1)).containsExactly(9, 8, 7);
            byte[] copy = p.server.fileContent(FILE1);
            copy[1] = 0;
            assertThat(p.server.fileContent(FILE1)).containsExactly(9, 8, 7);
            assertThat(Arrays.equals(p.server.fileContent(FILE2), new byte[2_000])).isTrue();
        }
    }
}
