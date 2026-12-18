# How to report a protocol anomaly

A protocol anomaly is a request from a client that the server cannot decode, or an answer that does not belong to
its exchange. Either the client or the server is at fault. Use this guide to log these anomalies and to send one to
the maintainers of the server, so that they can find the cause and fix the server when it is at fault.

## Turn on the reports

Set `anomalyReports(true)` on the builder:

```java
BACnetServer server = BACnetServer.builder()
        .device(1234, "Gateway")
        .vendor(999, "Example")
        .bindAddress(InetAddress.getByName("192.0.2.5"))
        .anomalyReports(true)
        .build();
```

The server then writes one line for each anomaly to the `System.Logger` named `com.monindo.protocol.bacnet.anomaly`,
at level `WARNING`. The server sends nothing to the network or to the maintainers. It still answers a malformed
confirmed request with a Reject, as before.

When the server [runs on a node](run-on-a-node.md), set it on the node. The server builder refuses it together with
`node(..)`:

```java
BACnetNode node = BACnetNode.builder()
        .bindAddress(InetAddress.getByName("192.168.10.5"))
        .device(1234, "gateway")
        .vendor(999, "Example")
        .anomalyReports(true)
        .build();
```

## Route the lines to your log

By default, `System.Logger` writes to `java.util.logging`. If your application uses another logging framework,
install its `System.Logger` bridge. Do not filter out level `WARNING` of the logger
`com.monindo.protocol.bacnet.anomaly`.

## Find the line of an anomaly

Each line starts with `BACnet anomaly report <id>`. One line holds the whole report. The diagnostic event of the
anomaly ends with `(report <id>)`. Search the log for the id to find the line.

## Read the line before you send it

The line holds the request, the versions of the library and of Java, and the name of the operating system. For a
confirmed request that the server cannot decode, the line holds the service parameters only.

The server removes from the request:

- the password of DeviceCommunicationControl and ReinitializeDevice, and keys,
- the contents of most character strings and octet strings, such as object names,
- the IP addresses: it writes `192.0.2.<n>` or `2001:db8::<n>` in their place.

Numbers stay in the request, such as object identifiers and values to write. Some strings stay too, for example the
strings inside structured values. If one of them must stay private, do not send the line. Do not change the line:
the maintainers check it against its hash.

The [report format](https://github.com/monindo/bacnet-java-common/blob/main/docs/bacnet/anomaly-reports.md) lists
every field and what stays in the request.

## Open the issue

1. Search the issues of the server for the signature in the issue title, for example
   `service/MALFORMED_DATAGRAM/read-property/1376`. If an issue has it, add your line there as a comment.
2. Otherwise, open the link in the line. It opens the issue form with its title filled in.
3. Paste the whole line into the field "Anomaly report".
4. Give the vendor, the model and the version of the client software or device that sent the request. The server does
   not know them.
5. Tell what the client did, and how often the anomaly occurs.
6. Submit the issue.

## Report a possible security issue

Some lines say `possible security issue in the library` and have no issue link. Do not open a public issue for
these lines. Send the line by e-mail, as the [security policy](../../SECURITY.md) tells.

## How often a line appears

- The server writes one line for an anomaly.
- It writes the same anomaly again at most once an hour, with the number of occurrences.
- It writes at most 10 lines in a minute.
