package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.ede.EdeDocument;
import com.monindo.protocol.bacnet.ede.EdeHeader;
import com.monindo.protocol.bacnet.ede.EdeLayout;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeStateText;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.EdeDevice;
import com.monindo.protocol.bacnet.server.EdeImport;
import com.monindo.protocol.bacnet.server.EdeImportException;
import com.monindo.protocol.bacnet.server.EdeImportIssue;
import com.monindo.protocol.bacnet.server.EdeImportIssue.Reason;
import com.monindo.protocol.bacnet.server.EdeImportOptions;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.LocalObject.Access;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/** EdeImport: from the rows of an EDE set to the objects of a server, one test per rule. */
class EdeImportTest {

    private static final int DEV = 7001;
    private static final EdeImportOptions LENIENT = EdeImportOptions.DEFAULT;

    private static ObjectIdentifier id(ObjectType type, int instance) {
        return ObjectIdentifier.of(type, instance);
    }

    private static EdePoint.Builder row(ObjectType type, int instance, String name) {
        return row(DEV, type, instance, name);
    }

    private static EdePoint.Builder row(int device, ObjectType type, int instance, String name) {
        return EdePoint.builder(device, id(type, instance)).keyName("key " + device + " " + name).objectName(name);
    }

    private static EdeSet set(List<EdeStateText> texts, EdePoint.Builder... rows) {
        return EdeSet.of(new EdeDocument(new EdeHeader("Tests", "1", "2026-12-19", "tests", EdeLayout.V2_3),
                java.util.Arrays.stream(rows).map(EdePoint.Builder::build).toList()), texts);
    }

    private static EdeSet set(EdePoint.Builder... rows) {
        return set(List.of(), rows);
    }

    private static LocalObject object(EdeDevice d, ObjectType type, int instance) {
        return d.objects().stream().filter(o -> o.identifier().equals(id(type, instance))).findFirst().orElseThrow();
    }

    private static EdeImportIssue issue(ObjectType type, int instance, int column, Reason reason) {
        return new EdeImportIssue(DEV, Optional.of(id(type, instance)), column, reason);
    }

    @Test
    @Requirement("REQ-EDE-101")
    void aRowOfASupportedTypeBecomesAnObjectAndOtherTypesAreSkipped() throws Exception {
        EdeDevice d = EdeImport.device(set(
                row(ObjectType.ANALOG_INPUT, 1, "Outside air"),
                row(ObjectType.SCHEDULE, 1, "Night"),
                row(ObjectType.DEVICE, DEV, "Plant").description("Plant room").settable(false).supportsCov(false),
                row(ObjectType.of(200), 1, "Meter").description("Energy meter"),
                row(ObjectType.NOTIFICATION_CLASS, 1, "Alarms"),
                row(ObjectType.MULTI_STATE_OUTPUT, 1, "Fan speed")), DEV, LENIENT);

        assertThat(d.instance()).isEqualTo(DEV);
        assertThat(d.name()).contains("Plant");
        assertThat(d.description()).contains("Plant room");
        assertThat(d.objects()).extracting(LocalObject::identifier)
                .containsExactly(id(ObjectType.ANALOG_INPUT, 1), id(ObjectType.of(200), 1));
        assertThat(object(d, ObjectType.of(200), 1).description()).contains("Energy meter");
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.SCHEDULE, 1, 4, Reason.UNSUPPORTED_TYPE),
                issue(ObjectType.NOTIFICATION_CLASS, 1, 4, Reason.UNSUPPORTED_TYPE),
                issue(ObjectType.MULTI_STATE_OUTPUT, 1, 14, Reason.NO_STATES));
    }

    @Test
    @Requirement("REQ-EDE-101")
    void theDeviceRowMustNameItsOwnDeviceOnce() throws Exception {
        EdeDevice d = EdeImport.device(set(
                row(ObjectType.DEVICE, DEV + 1, "Other"),
                row(ObjectType.ANALOG_VALUE, 1, "Value")), DEV, LENIENT);
        assertThat(d.name()).isEmpty();
        assertThat(d.issues()).containsExactly(issue(ObjectType.DEVICE, DEV + 1, 5, Reason.INVALID_VALUE));
        assertThat(d.points()).doesNotContainKey(id(ObjectType.DEVICE, DEV + 1));

        d = EdeImport.device(set(row(ObjectType.DEVICE, DEV, "First"), row(ObjectType.ANALOG_VALUE, 1, "Value")),
                DEV, LENIENT);
        assertThat(d.name()).contains("First");
        assertThat(d.issues()).isEmpty();
    }

    @Test
    @Requirement("REQ-EDE-102")
    void theColumnsGoToTheirProperties() throws Exception {
        String longText = "x".repeat(LocalObject.MAX_TEXT + 1);
        EdeDevice d = EdeImport.device(set(
                row(ObjectType.ANALOG_INPUT, 1, "Outside air").description("Outside air temperature")
                        .unitCode(62).minPresentValue(-40).maxPresentValue(60),
                row(ObjectType.BINARY_INPUT, 1, "Flame").unitCode(62).minPresentValue(0),
                row(ObjectType.ANALOG_VALUE, 1, "Only min").minPresentValue(10),
                row(ObjectType.ANALOG_VALUE, 2, "Min above max").minPresentValue(10).maxPresentValue(5),
                row(ObjectType.ANALOG_VALUE, 3, "Long description").description(longText),
                row(ObjectType.ANALOG_VALUE, 4, longText),
                row(ObjectType.ANALOG_INPUT, 2, "No COV").supportsCov(false),
                row(ObjectType.ANALOG_INPUT, 3, "Full range").minPresentValue(Double.parseDouble("-3.4028235E38"))
                        .maxPresentValue(Double.parseDouble("3.4028235E38")),
                row(ObjectType.ANALOG_INPUT, 4, "Beyond a float").minPresentValue(-1e39).maxPresentValue(0)),
                DEV, LENIENT);

        LocalObject ai = object(d, ObjectType.ANALOG_INPUT, 1);
        assertThat(ai.name()).isEqualTo("Outside air");
        assertThat(ai.description()).contains("Outside air temperature");
        assertThat(ai.units()).isEqualTo(62);
        assertThat(ai.minPresValue()).contains(-40f);
        assertThat(ai.maxPresValue()).contains(60f);
        assertThat(object(d, ObjectType.ANALOG_VALUE, 1).minPresValue()).isEmpty();
        assertThat(object(d, ObjectType.ANALOG_INPUT, 3).maxPresValue())
                .as("Float.MAX_VALUE as a collector writes it").contains(Float.MAX_VALUE);
        assertThat(object(d, ObjectType.ANALOG_INPUT, 3).minPresValue()).contains(-Float.MAX_VALUE);
        assertThat(object(d, ObjectType.ANALOG_VALUE, 3).description()).isEmpty();
        assertThat(d.objects()).extracting(LocalObject::identifier).doesNotContain(id(ObjectType.ANALOG_VALUE, 4));
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.BINARY_INPUT, 1, 8, Reason.NOT_FOR_THIS_TYPE),
                issue(ObjectType.BINARY_INPUT, 1, 15, Reason.NOT_FOR_THIS_TYPE),
                issue(ObjectType.ANALOG_VALUE, 1, 8, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_VALUE, 2, 8, Reason.INVALID_VALUE),
                issue(ObjectType.ANALOG_VALUE, 3, 6, Reason.INVALID_VALUE),
                issue(ObjectType.ANALOG_VALUE, 4, 3, Reason.INVALID_VALUE),
                issue(ObjectType.ANALOG_INPUT, 2, 11, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_INPUT, 4, 8, Reason.INVALID_VALUE));
    }

    @Test
    @Requirement("REQ-EDE-103")
    void thePresentValueDefaultIsTheRelinquishDefaultOfACommandableObject() throws Exception {
        List<EdeStateText> texts = List.of(new EdeStateText(1, List.of("a", "b", "c")));
        EdeDevice d = EdeImport.device(set(texts,
                row(ObjectType.ANALOG_OUTPUT, 1, "Setpoint").presentValueDefault(21.5),
                row(ObjectType.ANALOG_INPUT, 1, "Measure").presentValueDefault(3.5),
                row(ObjectType.BINARY_VALUE, 1, "Enable").settable(true).presentValueDefault(1),
                row(ObjectType.BINARY_INPUT, 1, "Flame").presentValueDefault(2),
                row(ObjectType.BINARY_INPUT, 2, "Minus zero").presentValueDefault(-0.0),
                row(ObjectType.MULTI_STATE_VALUE, 3, "Half state").stateTextReference(1).presentValueDefault(1.5),
                row(ObjectType.MULTI_STATE_VALUE, 1, "Mode").stateTextReference(1).presentValueDefault(3),
                row(ObjectType.MULTI_STATE_VALUE, 2, "Other mode").stateTextReference(1).presentValueDefault(4),
                row(ObjectType.ANALOG_OUTPUT, 2, "Damper").minPresentValue(0).maxPresentValue(100)
                        .presentValueDefault(150),
                row(ObjectType.ANALOG_OUTPUT, 3, "Setpoint without default").minPresentValue(20).maxPresentValue(90),
                row(ObjectType.ANALOG_VALUE, 1, "Value below its range").minPresentValue(20).maxPresentValue(90)
                        .presentValueDefault(5)), DEV, LENIENT);

        LocalObject ao = object(d, ObjectType.ANALOG_OUTPUT, 1);
        assertThat(ao.relinquishDefault()).contains(new BACnetValue.Real(21.5f));
        assertThat(ao.presentValue()).isEqualTo(new BACnetValue.Real(21.5f));
        LocalObject ai = object(d, ObjectType.ANALOG_INPUT, 1);
        assertThat(ai.presentValue()).isEqualTo(new BACnetValue.Real(3.5f));
        assertThat(ai.relinquishDefault()).isEmpty();
        assertThat(object(d, ObjectType.BINARY_VALUE, 1).relinquishDefault())
                .contains(new BACnetValue.Enumerated(1));
        assertThat(object(d, ObjectType.BINARY_INPUT, 1).presentValue()).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(object(d, ObjectType.MULTI_STATE_VALUE, 1).presentValue())
                .isEqualTo(new BACnetValue.Unsigned(3));
        assertThat(object(d, ObjectType.MULTI_STATE_VALUE, 2).presentValue())
                .isEqualTo(new BACnetValue.Unsigned(1));
        assertThat(object(d, ObjectType.ANALOG_OUTPUT, 2).relinquishDefault()).contains(new BACnetValue.Real(0f));
        assertThat(object(d, ObjectType.BINARY_INPUT, 2).presentValue()).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(object(d, ObjectType.ANALOG_OUTPUT, 3).relinquishDefault())
                .as("0.0 is outside the range: the minimum").contains(new BACnetValue.Real(20f));
        assertThat(object(d, ObjectType.ANALOG_VALUE, 1).presentValue()).isEqualTo(new BACnetValue.Real(20f));
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.BINARY_INPUT, 1, 7, Reason.INVALID_VALUE),
                issue(ObjectType.MULTI_STATE_VALUE, 3, 7, Reason.INVALID_VALUE),
                issue(ObjectType.MULTI_STATE_VALUE, 2, 7, Reason.INVALID_VALUE),
                issue(ObjectType.ANALOG_OUTPUT, 2, 7, Reason.INVALID_VALUE),
                issue(ObjectType.ANALOG_VALUE, 1, 7, Reason.INVALID_VALUE));
    }

    @Test
    @Requirement("REQ-EDE-104")
    void settableGivesTheAccessOfThePresentValue() throws Exception {
        EdeDevice d = EdeImport.device(set(
                row(ObjectType.ANALOG_VALUE, 1, "Y").settable(true),
                row(ObjectType.ANALOG_VALUE, 2, "Empty"),
                row(ObjectType.ANALOG_VALUE, 3, "N").settable(false),
                row(ObjectType.ANALOG_OUTPUT, 1, "Output N").settable(false),
                row(ObjectType.ANALOG_INPUT, 1, "Input Y").settable(true),
                row(ObjectType.BINARY_OUTPUT, 1, "Output empty")), DEV, LENIENT);

        assertThat(object(d, ObjectType.ANALOG_VALUE, 1).access()).isEqualTo(Access.COMMANDABLE);
        assertThat(object(d, ObjectType.ANALOG_VALUE, 2).access()).isEqualTo(Access.WRITABLE);
        assertThat(object(d, ObjectType.ANALOG_VALUE, 3).access()).isEqualTo(Access.READ_ONLY);
        assertThat(object(d, ObjectType.ANALOG_OUTPUT, 1).access()).isEqualTo(Access.COMMANDABLE);
        assertThat(object(d, ObjectType.ANALOG_INPUT, 1).access()).isEqualTo(Access.READ_ONLY);
        assertThat(object(d, ObjectType.BINARY_OUTPUT, 1).access()).isEqualTo(Access.COMMANDABLE);
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.ANALOG_OUTPUT, 1, 10, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_INPUT, 1, 10, Reason.NOT_KEPT));
    }

    @Test
    @Requirement("REQ-EDE-105")
    void theStateTextsGiveTheTextsAndTheNumberOfStates() throws Exception {
        List<EdeStateText> texts = List.of(new EdeStateText(1, List.of("Off", "On")),
                new EdeStateText(2, List.of("low", "", "high")), new EdeStateText(3, List.of("only active")));
        EdeDevice d = EdeImport.device(set(texts,
                row(ObjectType.BINARY_INPUT, 1, "Flame").stateTextReference(1),
                row(ObjectType.MULTI_STATE_INPUT, 1, "Stage").stateTextReference(2),
                row(ObjectType.MULTI_STATE_VALUE, 1, "No texts"),
                row(ObjectType.ANALOG_INPUT, 1, "Analog").stateTextReference(3),
                row(ObjectType.BINARY_VALUE, 1, "No texts either")), DEV, LENIENT);

        LocalObject bi = object(d, ObjectType.BINARY_INPUT, 1);
        assertThat(bi.inactiveText()).contains("Off");
        assertThat(bi.activeText()).contains("On");
        LocalObject msi = object(d, ObjectType.MULTI_STATE_INPUT, 1);
        assertThat(msi.numberOfStates()).isEqualTo(3);
        assertThat(msi.stateText()).containsExactly("low", "", "high");
        assertThat(object(d, ObjectType.BINARY_VALUE, 1).activeText()).isEmpty();
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.MULTI_STATE_VALUE, 1, 14, Reason.NO_STATES),
                issue(ObjectType.ANALOG_INPUT, 1, 14, Reason.NOT_FOR_THIS_TYPE));
    }

    @Test
    @Requirement("REQ-EDE-106")
    void limitsAndNotificationClassMakeAnAlarmOnlyWithAPriority() throws Exception {
        EdeSet set = set(
                row(ObjectType.ANALOG_INPUT, 1, "Supply air").highLimit(30).lowLimit(10).notificationClass(5),
                row(ObjectType.ANALOG_INPUT, 2, "High only").highLimit(30),
                row(ObjectType.ANALOG_INPUT, 3, "Upside down").highLimit(5).lowLimit(10).notificationClass(1),
                row(ObjectType.BINARY_INPUT, 1, "Flame").highLimit(1).notificationClass(5));

        EdeDevice plain = EdeImport.device(set, DEV, LENIENT);
        assertThat(object(plain, ObjectType.ANALOG_INPUT, 1).outOfRange()).isEmpty();
        assertThat(object(plain, ObjectType.ANALOG_INPUT, 1).eventReporting()).isEmpty();
        assertThat(plain.issues()).startsWith(
                issue(ObjectType.ANALOG_INPUT, 1, 12, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_INPUT, 1, 13, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_INPUT, 1, 17, Reason.NOT_KEPT));

        EdeDevice alarms = EdeImport.device(set, DEV, LENIENT.withEventPriority(100));
        LocalObject ai = object(alarms, ObjectType.ANALOG_INPUT, 1);
        assertThat(ai.outOfRange()).contains(new LocalObject.OutOfRange(30f, 10f, 0f, true, true, 0));
        LocalObject.EventReporting reporting = ai.eventReporting().orElseThrow();
        assertThat(reporting.notificationClass()).isEqualTo(5L);
        assertThat(reporting.eventType()).isEqualTo(EventType.OUT_OF_RANGE);
        assertThat(reporting).isEqualTo(LocalObject.EventReporting.alarm(5, EventType.OUT_OF_RANGE, 100));
        assertThat(alarms.issues()).containsExactly(
                issue(ObjectType.ANALOG_INPUT, 2, 12, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_INPUT, 3, 12, Reason.INVALID_VALUE),
                issue(ObjectType.BINARY_INPUT, 1, 12, Reason.NOT_FOR_THIS_TYPE),
                issue(ObjectType.BINARY_INPUT, 1, 17, Reason.NOT_KEPT));
    }

    @Test
    @Requirement("REQ-EDE-107")
    void theReportFollowsTheRowsAndAStrictImportStopsAtTheFirstIssue() throws Exception {
        String secret = "SECRET-TEXT";
        EdeSet set = set(
                row(ObjectType.DEVICE, DEV, "Plant " + secret),
                row(ObjectType.ANALOG_VALUE, 1, secret).supportsCov(false).description(secret),
                row(ObjectType.ANALOG_VALUE, 2, secret),
                row(ObjectType.ANALOG_VALUE, 3, "Plant " + secret),
                row(ObjectType.CALENDAR, 1, secret));

        EdeDevice d = EdeImport.device(set, DEV, LENIENT);
        assertThat(d.issues()).containsExactly(
                issue(ObjectType.ANALOG_VALUE, 1, 11, Reason.NOT_KEPT),
                issue(ObjectType.ANALOG_VALUE, 2, 3, Reason.DUPLICATE_NAME),
                issue(ObjectType.ANALOG_VALUE, 3, 3, Reason.DUPLICATE_NAME),
                issue(ObjectType.CALENDAR, 1, 4, Reason.UNSUPPORTED_TYPE));
        assertThat(d.issues()).allSatisfy(i -> assertThat(i.toString()).doesNotContain(secret));
        assertThat(d.issues().get(1)).hasToString("device 7001, analog-value,2, column 3: DUPLICATE_NAME");

        assertThatThrownBy(() -> EdeImport.device(set, DEV, LENIENT.withStrict(true)))
                .isInstanceOf(EdeImportException.class)
                .satisfies(e -> assertThat(((EdeImportException) e).issue()).contains(d.issues().get(0)))
                .message().doesNotContain(secret);
        assertThatThrownBy(() -> EdeImport.devices(set, LENIENT.withStrict(true)))
                .isInstanceOf(EdeImportException.class);
    }

    @Test
    @Requirement("REQ-EDE-108")
    void theKeynameAndTheVendorAddressStayWithTheApplication() throws Exception {
        EdeDevice d = EdeImport.device(set(row(ObjectType.ANALOG_INPUT, 1, "Outside air").keyName("Plant.AI1")
                .vendorAddress("T3.40.07")), DEV, LENIENT);
        EdePoint p = d.points().get(id(ObjectType.ANALOG_INPUT, 1));
        assertThat(p.keyName()).isEqualTo("Plant.AI1");
        assertThat(p.vendorAddress()).contains("T3.40.07");
        LocalObject ai = object(d, ObjectType.ANALOG_INPUT, 1);
        assertThat(ai.name()).isEqualTo("Outside air");
        assertThat(ai.addedProperties()).isEmpty();
        assertThat(d.issues()).isEmpty();
    }

    @Test
    @Requirement("REQ-EDE-109")
    void theBoundsRefuseTheSetBeforeAnObjectIsBuilt() throws Exception {
        EdeSet set = set(
                row(1, ObjectType.DEVICE, 1, "one"), row(1, ObjectType.ANALOG_VALUE, 1, "a"),
                row(1, ObjectType.ANALOG_VALUE, 2, "b"),
                row(2, ObjectType.ANALOG_VALUE, 1, "c"),
                row(3, ObjectType.ANALOG_VALUE, 1, "d"));

        assertThatThrownBy(() -> EdeImport.devices(set, LENIENT.withBounds(2, 10)))
                .isInstanceOf(EdeImportException.class).hasMessageContaining("3 devices")
                .satisfies(e -> assertThat(((EdeImportException) e).issue()).isEmpty());
        assertThatThrownBy(() -> EdeImport.devices(set, LENIENT.withBounds(10, 1)))
                .isInstanceOf(EdeImportException.class).hasMessageContaining("device 1 has 2 rows");
        assertThat(EdeImport.device(set, 1, LENIENT.withBounds(1, 2)).objects())
                .as("the Device row does not count").hasSize(2);
        assertThatThrownBy(() -> EdeImport.device(set, 4, LENIENT)).isInstanceOf(EdeImportException.class)
                .hasMessageContaining("no row of device 4");
        assertThatThrownBy(() -> EdeImport.device(set, -1, LENIENT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EdeImport.device(set, ObjectIdentifier.MAX_INSTANCE, LENIENT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(EdeImport.devices(set, LENIENT)).extracting(EdeDevice::instance).containsExactly(1, 2, 3);
    }

    @Test
    void theOptionsCheckTheirValues() {
        assertThatThrownBy(() -> LENIENT.withBounds(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LENIENT.withBounds(1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LENIENT.withEventPriority(256)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LENIENT.withEventPriority(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(LENIENT.withEventPriority(0).eventPriority()).isEqualTo(OptionalInt.of(0));
        assertThatThrownBy(() -> new EdeImportIssue(1, Optional.empty(), 18, Reason.NOT_KEPT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new EdeImportIssue(1, Optional.empty(), 0, Reason.NOT_KEPT))
                .hasToString("device 1, whole row: NOT_KEPT");
    }
}
