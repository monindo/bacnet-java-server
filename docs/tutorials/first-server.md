# Make your first server

In this tutorial you write a small BACnet device on your computer. It gives a temperature, refuses writes, and then
accepts writes to one valve. You need no real device. No packet leaves your computer.

You need:

- a computer with macOS or Linux;
- JDK 21 or later and Maven 3.9 or later;
- the `bacnet` command of [bacnet-cli](https://github.com/monindo/bacnet-cli), to read and write the device;
- two terminal windows.

## 1. Make a project

Make a Maven project and [add the dependency](../../README.md#add-the-dependency) `bacnet-server`.

## 2. Write the program

Save this text as `FirstServer.java`, in the Java source directory of the project:

```java
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.net.InetAddress;

public final class FirstServer {

    public static void main(String[] args) throws Exception {
        InetAddress local = InetAddress.getByName("127.0.0.1");
        try (BACnetServer server = BACnetServer.builder()
                .device(1234, "First server")
                .vendor(999, "Example")
                .bindAddress(local)
                .port(47809)
                .broadcastAddress(local)
                .broadcastPort(47810)
                .anomalyReports(true)
                .build()) {
            server.addObject(LocalObject.analogInput(1, "Outside air").units(62).presentValue(12.5f).build());
            server.addObject(LocalObject.analogOutput(1, "Valve").units(98).range(0f, 100f).build());
            server.start();
            System.out.println("device 1234 on 127.0.0.1:47809");
            Thread.currentThread().join();
        }
    }
}
```

- `device` gives the instance and the name of the device. `vendor` gives your vendor identifier: 999 is only for this
  example.
- `bindAddress` has no default: you choose the network that can reach the server. Here it is the loopback interface.
- The loopback interface has no broadcast address on every system. So the server sends its broadcasts to port 47810,
  where the command listens.
- The device has two objects: a temperature in degrees Celsius (unit 62) and a valve in percent (unit 98).

## 3. Read the value

1. Run the program in the first terminal, or in your development environment.
2. In the second terminal, give the network settings to the command:

```bash
alias device="bacnet --bind 127.0.0.1 --port 47810 --broadcast 127.0.0.1:47809"
```

3. Read the temperature:

```bash
device read 1234 analog-input,1
```

The value is 12.5.

## 4. See a refused write

```bash
device write 1234 analog-output,1 25 --priority 8
```

Answer `yes` to the question. The device refuses the write with the error `write-access-denied`. A server accepts no
write until you permit it.

## 5. Permit writes to the valve

1. Stop the program with Ctrl+C.
2. Add these imports:

```java
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
```

3. Add these lines before `.build()) {`:

```java
                .writePolicy(w -> w.object().equals(ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1)))
                .writeListener(w -> System.out.println("written: " + w.object() + " = " + w.value()))
```

4. Run the program, then send the write again. The device accepts it, and the program prints a line that starts with
   `written:`.
5. Read the valve with `device read 1234 analog-output,1`. The value is 25.
6. Release the valve, so that the command does not stay in the device:

```bash
device relinquish 1234 analog-output,1 --priority 8
```

The valve is 0 again. The write used priority 8. A device keeps one value for each priority, and uses the most
important one.

7. Stop the program with Ctrl+C.

This policy accepts the write from any computer that can reach the server. That is safe here, because the server
listens only on your computer. On a network, also check the address of the client, as
[the API page](../reference/api-overview.md#starting-a-server) shows.

## Next steps

- [API](../reference/api-overview.md): the other object types, policies and handlers.
- [Persist state](../how-to/persist-state.md): keep the changes of clients across restarts.
- [Simulate a device from its EDE file](simulate-a-device-from-its-ede-file.md), without code.
