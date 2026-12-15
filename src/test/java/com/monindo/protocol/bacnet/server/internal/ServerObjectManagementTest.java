package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.ObjectManagementCodec;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Hex;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.server.RemoteObjectManagement;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** CreateObject and DeleteObject against the library's server (REQ-OM-001..003, SEC-SRV-010). */
@Timeout(30)
class ServerObjectManagementTest {

    private static final ObjectIdentifier AV7 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 7);

    private static PropertyValue value(PropertyIdentifier p, BACnetValue v) {
        return new PropertyValue(PropertyReference.of(p), v, null);
    }

    private static LoopbackPair allowAll(List<RemoteObjectManagement> seen) throws Exception {
        return LoopbackPair.start(b -> b.objectManagementPolicy(ObjectManagementPolicy.allowAll())
                .objectManagementListener(seen::add).writePolicy(WritePolicy.allowAll()), s -> { });
    }

    @Test
    @Requirement("SEC-SRV-010")
    void objectManagementIsDeniedByDefault() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> { })) {
            BACnetError denied = new BACnetError(ErrorClass.SERVICES, ErrorCode.SERVICE_REQUEST_DENIED);
            assertThat(errorOf(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.ANALOG_VALUE,
                    List.of()))).isEqualTo(denied);
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AV1)))
                    .isEqualTo(denied);
            // The policy runs before the model: an object that does not exist gets the same refusal.
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, AV7))).isEqualTo(denied);
            assertThat(p.server.objects()).contains(ServerLoopbackTest.AV1).doesNotContain(
                    ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 0));
            assertThat(p.server.statistics().objectManagementDenied()).isEqualTo(3);
            assertThat(p.server.statistics().objectManagementAccepted()).isZero();
            p.awaitEvent(DiagnosticEvent.Kind.OBJECT_MANAGEMENT_DENIED);
        }
    }

    @Test
    @Requirement({"REQ-OM-001", "REQ-OM-002", "REQ-OM-005"})
    void createdObjectsAreServedAndCanBeDeleted() throws Exception {
        List<RemoteObjectManagement> seen = new CopyOnWriteArrayList<>();
        try (LoopbackPair p = allowAll(seen)) {
            BACnetValue revision = await(p.client.readProperty(ServerLoopbackTest.DEVICE,
                    ServerLoopbackTest.DEVICE_OID, PropertyReference.of(PropertyIdentifier.DATABASE_REVISION)));
            ObjectIdentifier created = await(p.client.createObject(ServerLoopbackTest.DEVICE,
                    ObjectType.ANALOG_VALUE, List.of(
                            value(PropertyIdentifier.OBJECT_NAME, BACnetValue.CharacterString.of("lab-av-new")),
                            value(PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Real(4.5f)),
                            value(PropertyIdentifier.UNITS, new BACnetValue.Enumerated(62)),
                            value(PropertyIdentifier.COV_INCREMENT, new BACnetValue.Real(0.5f)),
                            value(PropertyIdentifier.DESCRIPTION, BACnetValue.CharacterString.of("made remotely")),
                            value(PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Bool(false)))));
            // The lowest free instance: AV1 is taken by the standard objects, AV0 is not.
            assertThat(created).isEqualTo(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 0));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, created,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE)))).isEqualTo(new BACnetValue.Real(4.5f));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, created,
                    PropertyReference.of(PropertyIdentifier.OBJECT_NAME))))
                    .isEqualTo(BACnetValue.CharacterString.of("lab-av-new"));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.DEVICE_OID,
                    PropertyReference.of(PropertyIdentifier.DATABASE_REVISION)))).isNotEqualTo(revision);
            // Created objects are writable, through the WritePolicy.
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, created,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(6f), Priority.LOWEST));

            ObjectIdentifier byId = await(p.client.createObject(ServerLoopbackTest.DEVICE,
                    ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 9), List.of(
                            value(PropertyIdentifier.NUMBER_OF_STATES, new BACnetValue.Unsigned(4)),
                            value(PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Unsigned(3)))));
            assertThat(byId).isEqualTo(ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 9));
            ObjectIdentifier bv = await(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.BINARY_VALUE,
                    List.of()));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, bv,
                    PropertyReference.of(PropertyIdentifier.OBJECT_NAME))))
                    .isEqualTo(BACnetValue.CharacterString.of("binary-value-0"));

            await(p.client.deleteObject(ServerLoopbackTest.DEVICE, created));
            assertThat(p.server.objects()).doesNotContain(created);
            assertThat(errorOf(p.client.readProperty(ServerLoopbackTest.DEVICE, created,
                    PropertyReference.of(PropertyIdentifier.OBJECT_NAME))))
                    .isEqualTo(new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, created)))
                    .isEqualTo(new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
            assertThat(p.server.statistics().objectManagementAccepted()).isEqualTo(4);
            p.awaitEvent(DiagnosticEvent.Kind.OBJECT_MANAGEMENT_ACCEPTED);
            for (int i = 0; i < 100 && seen.size() < 4; i++) {
                Thread.sleep(20);
            }
            assertThat(seen).hasSize(4);
            assertThat(seen.getFirst()).isInstanceOfSatisfying(RemoteObjectManagement.Create.class,
                    c -> assertThat(c.optionalObject()).contains(created));
            assertThat(seen.getLast()).isInstanceOfSatisfying(RemoteObjectManagement.Delete.class,
                    d -> assertThat(d.object()).isEqualTo(created));
        }
    }

    @Test
    @Requirement("REQ-OM-003")
    void theDeviceObjectCannotBeDeletedWhateverThePolicy() throws Exception {
        BACnetError refused = new BACnetError(ErrorClass.OBJECT, ErrorCode.OBJECT_DELETION_NOT_PERMITTED);
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> { })) {
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, ServerLoopbackTest.DEVICE_OID)))
                    .isEqualTo(refused);
            assertThat(p.server.statistics().objectManagementDenied()).isZero();
        }
        try (LoopbackPair p = allowAll(new CopyOnWriteArrayList<>())) {
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, ServerLoopbackTest.DEVICE_OID)))
                    .isEqualTo(refused);
        }
    }

    private static void assertCreateError(LoopbackPair p, ObjectIdentifier object, List<PropertyValue> values,
                                          ErrorClass errorClass, ErrorCode code, long element) {
        try {
            await(p.client.createObject(ServerLoopbackTest.DEVICE, object, values));
        } catch (BACnetErrorException e) {
            assertThat(e.error()).isEqualTo(new BACnetError(errorClass, code));
            assertThat(e.firstFailedElement().orElse(0)).isEqualTo(element);
            return;
        } catch (Exception e) {
            throw new AssertionError("expected a CreateObject-Error, got " + e, e);
        }
        throw new AssertionError("expected a CreateObject-Error, got success");
    }

    @Test
    @Requirement({"REQ-OM-001", "REQ-OM-004", "REQ-OM-006"})
    void createObjectErrorsNameTheFailingElement() throws Exception {
        try (LoopbackPair p = allowAll(new CopyOnWriteArrayList<>())) {
            assertCreateError(p, ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 50), List.of(),
                    ErrorClass.OBJECT, ErrorCode.DYNAMIC_CREATION_NOT_SUPPORTED, 0);
            assertCreateError(p, ServerLoopbackTest.AV1, List.of(),
                    ErrorClass.OBJECT, ErrorCode.OBJECT_IDENTIFIER_ALREADY_EXISTS, 0);
            assertCreateError(p, AV7, List.of(
                    value(PropertyIdentifier.OBJECT_NAME, BACnetValue.CharacterString.of("Setpoint"))),
                    ErrorClass.PROPERTY, ErrorCode.DUPLICATE_NAME, 1);
            assertCreateError(p, AV7, List.of(
                    value(PropertyIdentifier.DESCRIPTION, BACnetValue.CharacterString.of("ok")),
                    value(PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Bool(true))),
                    ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 2);
            assertCreateError(p, AV7, List.of(
                    value(PropertyIdentifier.STATUS_FLAGS, new BACnetValue.BitString(false, false, false, false))),
                    ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED, 1);
            assertCreateError(p, AV7, List.of(
                    value(PropertyIdentifier.NUMBER_OF_STATES, new BACnetValue.Unsigned(3))),
                    ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Real(1f))),
                    ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.UNITS, new BACnetValue.Real(1f))),
                    ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.UNITS, new BACnetValue.Enumerated(70_000))),
                    ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.COV_INCREMENT,
                    new BACnetValue.Enumerated(1))), ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.COV_INCREMENT, new BACnetValue.Real(-1f))),
                    ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, 1);
            ObjectIdentifier msv = ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 8);
            assertCreateError(p, msv, List.of(value(PropertyIdentifier.NUMBER_OF_STATES,
                    new BACnetValue.Unsigned(0))), ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, 1);
            assertCreateError(p, msv, List.of(value(PropertyIdentifier.NUMBER_OF_STATES,
                    new BACnetValue.Real(2f))), ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 1);
            assertCreateError(p, msv, List.of(
                    value(PropertyIdentifier.NUMBER_OF_STATES, new BACnetValue.Unsigned(2)),
                    value(PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Unsigned(3))),
                    ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, 2);
            assertCreateError(p, AV7, List.of(new PropertyValue(
                    PropertyReference.of(PropertyIdentifier.DESCRIPTION, 1), BACnetValue.CharacterString.of("x"),
                    null)), ErrorClass.PROPERTY, ErrorCode.PROPERTY_IS_NOT_AN_ARRAY, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.OBJECT_NAME, new BACnetValue.Real(1f))),
                    ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 1);
            assertCreateError(p, AV7, List.of(value(PropertyIdentifier.OBJECT_NAME,
                    BACnetValue.CharacterString.of(""))), ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, 1);
            assertThat(p.server.objects()).doesNotContain(AV7, ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 50), msv);
            assertThat(p.server.statistics().objectManagementAccepted()).isZero();
        }
    }

    @Test
    @Requirement("SEC-SRV-004")
    void createObjectStopsAtMaxObjects() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> b.objectManagementPolicy(ObjectManagementPolicy.allowAll())
                .limits(ServerLimits.builder().maxObjects(7).build()), s -> { })) {
            // Six standard objects: one more fits.
            await(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.BINARY_VALUE, List.of()));
            assertCreateError(p, AV7, List.of(), ErrorClass.RESOURCES, ErrorCode.NO_SPACE_FOR_OBJECT, 0);
            assertThat(p.server.objects()).hasSize(8); // with the Device object
        }
    }

    @Test
    @Requirement({"REQ-OM-001", "SEC-SRV-010"})
    void wireLevelChecks() throws Exception {
        try (LoopbackPair p = allowAll(new CopyOnWriteArrayList<>())) {
            // Corpus OM-001: CreateObject analog-value with Object_Name lab-av-new; a repeat of the same request
            // (same invoke id, same source) is answered from the response cache and creates one object only.
            byte[] create = Hex.bytes("0e09020f1e094d2e750d00626e6c61622d61762d6e65772f1f");
            Apdu first = p.raw(1, ServiceChoice.CREATE_OBJECT, create);
            Apdu again = p.raw(1, ServiceChoice.CREATE_OBJECT, create);
            assertThat(first).isInstanceOf(Apdu.ComplexAck.class);
            assertThat(again).isInstanceOf(Apdu.ComplexAck.class);
            ObjectIdentifier created = ObjectManagementCodec.decodeCreateObjectAck(
                    ((Apdu.ComplexAck) first).parameters(), DecodeLimits.DEFAULT);
            assertThat(ObjectManagementCodec.decodeCreateObjectAck(((Apdu.ComplexAck) again).parameters(),
                    DecodeLimits.DEFAULT)).isEqualTo(created);
            assertThat(p.server.statistics().objectManagementAccepted()).isEqualTo(1);

            // A wildcard instance and an out-of-range initial-value priority are CreateObject-Errors.
            Apdu wildcard = p.raw(2, ServiceChoice.CREATE_OBJECT, ObjectManagementCodec.encodeCreateObject(
                    ObjectIdentifier.of(ObjectType.ANALOG_VALUE, ObjectIdentifier.WILDCARD_INSTANCE), List.of(),
                    64));
            assertThat(wildcard).isInstanceOf(Apdu.Error.class);
            Apdu priority = p.raw(3, ServiceChoice.CREATE_OBJECT, Hex.bytes("0e0902" + "0f" + "1e" + "0955"
                    + "2e" + "4440a00000" + "2f" + "3911" + "1f"));
            assertThat(priority).isInstanceOf(Apdu.Error.class);
            assertThat(ErrorCodec.decodeError(ServiceChoice.CREATE_OBJECT, ((Apdu.Error) priority).parameters(),
                    DecodeLimits.DEFAULT).error()).isEqualTo(new BACnetError(ErrorClass.SERVICES,
                    ErrorCode.PARAMETER_OUT_OF_RANGE));

            // Malformed requests are rejected before any policy or model.
            assertThat(p.raw(4, ServiceChoice.CREATE_OBJECT, new byte[] {0x09, 0x00}))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(5, ServiceChoice.DELETE_OBJECT, new byte[0])).isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(6, ServiceChoice.DELETE_OBJECT, Hex.bytes("c400800002c400800002")))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.server.statistics().objectManagementAccepted()).isEqualTo(1);
        }
    }
}
