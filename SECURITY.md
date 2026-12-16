# Security policy

## Report a vulnerability

Send an e-mail to [dev@monindo.com](mailto:dev@monindo.com). Do not open a public issue for a vulnerability
that has no fix yet.

Include in your report:

1. The repository and the version.
2. What an attacker can do, and what access the attacker needs.
3. The steps, a packet capture or a test that shows the problem.
4. The name to credit, if you want one.

Do not test on an installation that you do not own. Remove passwords, private keys and site data from captures.

One report is enough for bacnet-java-common, bacnet-java-client and bacnet-java-server: the same team maintains them.

## What happens next

The maintainers reproduce the problem and find the affected versions. They publish a new version with the fix, and
describe the vulnerability in its release notes. Please keep the details private until then.

## Supported versions

The latest release receives security fixes.

## What is a vulnerability

Examples:

- A message from the network stops the library, or uses memory, threads or time without a limit.
- The server executes a write or a command that its policies must refuse.
- A password or a private key appears in a log, an event or an exception.
- BACnet/SC accepts a peer that its certificate settings must refuse.

BACnet/IP has no authentication and no encryption. That a host on the network can read the traffic or forge a sender
address is a limit of the protocol, not a vulnerability of this library. Use a segmented network and a firewall, or
BACnet/SC.
