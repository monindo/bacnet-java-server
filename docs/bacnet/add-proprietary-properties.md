# How to add proprietary properties and objects

Use this guide to publish data that the standard object types do not have. The server serves it to any client with
ReadProperty, ReadPropertyMultiple and SubscribeCOVProperty.

## Add a property to a standard object

Use a property identifier of 512 or above. Lower identifiers belong to the standard.

```java
PropertyIdentifier serial = PropertyIdentifier.of(1000);
server.addObject(LocalObject.analogValue(1, "setpoint")
        .presentValue(20f)
        .property(serial, BACnetValue.CharacterString.of("B-1"))
        .build());
```

## Let clients write the property

1. Declare the property with `writableProperty`.
2. Install a `WritePolicy` that permits the write. The default refuses every write.

```java
LocalObject.analogValue(1, "setpoint").writableProperty(serial, new BACnetValue.Unsigned(7)).build();
```

A new value must have the datatype of the value that you declared. The server refuses other datatypes.

## Publish an array

```java
.writableArrayProperty(PropertyIdentifier.of(1001),
        List.of(new BACnetValue.Real(1f), new BACnetValue.Real(2f)))
```

A client reads and writes it whole or one element at a time. The size of the array does not change.

## Add an object of a proprietary type

Use an object type from 128 to 1023.

```java
server.addObject(LocalObject.proprietary(ObjectType.of(300), 1, "boiler")
        .property(PropertyIdentifier.of(1000), BACnetValue.CharacterString.of("B-1"))
        .build());
```

The object has `Object_Identifier`, `Object_Name`, `Object_Type`, `Property_List` and your properties. It has no COV
reporting of its own.

## Add a property to the Device object

Declare it on the server builder. Network clients cannot write it.

```java
BACnetServer.builder().deviceProperty(PropertyIdentifier.of(1003), BACnetValue.CharacterString.of("north"));
```

## Change a value from your application

```java
server.setProperty(object, serial, new BACnetValue.Unsigned(8));
BACnetValue value = server.property(object, serial);
```

COV subscribers to the property get a notification.

## Proprietary datatypes

Use `BACnetValue.Constructed` and `BACnetValue.Context` for a datatype of your own. A client receives the same values.

## Limits

- An object takes at most 256 added properties.
- ReadPropertyMultiple returns added properties for `ALL` and `OPTIONAL`, not for `REQUIRED`.
