# Build bacnet-java-server and report issues

## Build from source

You need JDK 21 or later and Maven 3.9 or later.

1. Clone `bacnet-java-common`, `bacnet-java-client` and `bacnet-java-server` into the same parent directory.
   The builds find each other by this layout.
2. In `bacnet-java-common`, run `mvn -B install`.
3. In `bacnet-java-client`, run `mvn -B install`. The server tests use the client.
4. In `bacnet-java-server`, run `mvn -B verify`.

The build compiles the code, runs the tests, measures the test coverage and runs SpotBugs. A failure in one of
these steps stops the build.

## Run the tests

Run `mvn -B verify` in the repository.

- The tests do not need a network. They use the loopback interface only.
- The test data comes from the bacnet-java-common test-jar. Its files are copies of the project's reference data. Do
  not edit them: the next release replaces them.
- Some tests check the project's own records, which are not part of the source release. The build reports these
  tests as skipped.

## Report a bug or ask for a feature

Open an issue in the GitHub repository. For a bug, give:

1. The version of the library and of Java.
2. What you did, what you expected and what happened.
3. The device or software at the other end, and a packet capture if you have one. Remove passwords and site data.

For a vulnerability, do not open an issue. Read [SECURITY.md](SECURITY.md).

## Code contributions

The project does not accept code contributions. Pull requests are closed without a review. Describe the problem or
the feature in an issue instead.
