package com.monindo.protocol.bacnet.server;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The Network Port object a server with a BACnet/SC node serves (Network_Type SECURE_CONNECT, 135-2020cc clause
 * 12.56): its identity, and the block of four File objects the standard requires for the port's certificates.
 *
 * <p>Every property of the port is read-only over the network unless an {@link ScPortStore} is set <em>and</em> the
 * server's {@link WritePolicy} permits the write: the library's default of refusing every write is unchanged.
 *
 * <p>The four File objects take consecutive instances from {@link #certificateFiles()}: the operational certificate,
 * the two issuer (CA) certificates and the certificate signing request. They exist whether or not a store is set; they
 * are named after the port ("&lt;name&gt; operational certificate", ...). The block, the port and the application's own
 * objects share one instance space: a clash is refused when the object is added.
 */
public final class ScNetworkPort {

    /** Longest port name: the names of the four files append up to 40 characters. */
    public static final int MAX_NAME = 200;
    static final int MAX_INSTANCE = 4_194_302;
    /** The smallest size of a certificate File, in octets. */
    public static final int MIN_FILE_SIZE = 2_048;
    /** The largest size of a certificate File, in octets. */
    public static final int MAX_FILE_SIZE = 65_536;
    /** The default size of a certificate File, in octets. */
    public static final int DEFAULT_FILE_SIZE = 16_384;

    private final int instance;
    private final String name;
    private final String description;
    private final int networkNumber;
    private final int certificateFiles;
    private final int certificateFileSize;
    private final ScPortStore store;

    private ScNetworkPort(Builder b) {
        this.instance = b.instance;
        this.name = b.name;
        this.description = b.description;
        this.networkNumber = b.networkNumber;
        this.certificateFiles = b.certificateFiles;
        this.certificateFileSize = b.certificateFileSize;
        this.store = b.store;
    }

    /**
     * Starts a port description.
     *
     * @param instance the Network Port instance, 0..4194302
     * @param name     the Object_Name, 1..{@value #MAX_NAME} characters
     * @return a new builder
     * @throws IllegalArgumentException if the instance or the name is out of range
     */
    public static Builder builder(int instance, String name) {
        return new Builder(instance, name);
    }

    /**
     * The instance of the Network Port object.
     *
     * @return 0 to 4194302
     */
    public int instance() {
        return instance;
    }

    /**
     * The Object_Name of the Network Port object.
     *
     * @return the name
     */
    public String name() {
        return name;
    }

    /**
     * The Description of the Network Port object.
     *
     * @return the description, or empty if not set
     */
    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    /**
     * The configured Network_Number (quality CONFIGURED), empty when not set (0, quality UNKNOWN).
     *
     * @return the number, or empty
     */
    public OptionalInt networkNumber() {
        return networkNumber == 0 ? OptionalInt.empty() : OptionalInt.of(networkNumber);
    }

    /**
     * The instance of the operational certificate File; the next three instances hold the other files.
     *
     * @return the instance
     */
    public int certificateFiles() {
        return certificateFiles;
    }

    /**
     * The largest size of each certificate File in octets.
     *
     * @return the size, {@value #MIN_FILE_SIZE} to {@value #MAX_FILE_SIZE}; default {@value #DEFAULT_FILE_SIZE}
     */
    public int certificateFileSize() {
        return certificateFileSize;
    }

    /**
     * The store that makes the port configurable, empty for a read-only port.
     *
     * @return the store, or empty
     */
    public Optional<ScPortStore> store() {
        return Optional.ofNullable(store);
    }

    @Override
    public String toString() {
        return "ScNetworkPort[" + instance + " " + name + ", certificate files " + certificateFiles + ".."
                + (certificateFiles + 3) + (store != null ? ", with store" : ", read-only") + "]";
    }

    /** The builder of {@link ScNetworkPort}; {@link #certificateFiles(int)} is required. */
    public static final class Builder {
        private final int instance;
        private final String name;
        private String description;
        private int networkNumber;
        private int certificateFiles = -1;
        private int certificateFileSize = DEFAULT_FILE_SIZE;
        private ScPortStore store;

        private Builder(int instance, String name) {
            Objects.requireNonNull(name, "name");
            if (instance < 0 || instance > MAX_INSTANCE) {
                throw new IllegalArgumentException("instance must be in 0.." + MAX_INSTANCE);
            }
            if (name.isBlank() || name.length() > MAX_NAME) {
                throw new IllegalArgumentException("name must be 1.." + MAX_NAME + " characters");
            }
            this.instance = instance;
            this.name = name;
        }

        /**
         * The Description property (at most {@link LocalObject#MAX_TEXT} characters).
         *
         * @param text the description
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder description(String text) {
            Objects.requireNonNull(text, "description");
            if (text.length() > LocalObject.MAX_TEXT) {
                throw new IllegalArgumentException("description longer than " + LocalObject.MAX_TEXT);
            }
            this.description = text;
            return this;
        }

        /**
         * The Network_Number, 1..65534; the quality is then CONFIGURED. Without it: 0 and UNKNOWN.
         *
         * @param number the network number, 1 to 65534
         * @return this builder
         * @throws IllegalArgumentException if the number is out of range
         */
        public Builder networkNumber(int number) {
            if (number < 1 || number > 65_534) {
                throw new IllegalArgumentException("network number must be in 1..65534");
            }
            this.networkNumber = number;
            return this;
        }

        /**
         * The instance of the first of the four consecutive certificate Files (required).
         *
         * @param firstInstance the instance of the first File object
         * @return this builder
         * @throws IllegalArgumentException if the four instances are not all in 0 to 4194302
         */
        public Builder certificateFiles(int firstInstance) {
            if (firstInstance < 0 || firstInstance + 3 > MAX_INSTANCE) {
                throw new IllegalArgumentException("the four file instances must lie in 0.." + MAX_INSTANCE);
            }
            this.certificateFiles = firstInstance;
            return this;
        }

        /**
         * The largest size of each certificate File, {@value #MIN_FILE_SIZE}..{@value #MAX_FILE_SIZE} octets.
         *
         * @param octets the size
         * @return this builder
         * @throws IllegalArgumentException if the size is out of range
         */
        public Builder certificateFileSize(int octets) {
            if (octets < MIN_FILE_SIZE || octets > MAX_FILE_SIZE) {
                throw new IllegalArgumentException("file size must be in " + MIN_FILE_SIZE + ".." + MAX_FILE_SIZE);
            }
            this.certificateFileSize = octets;
            return this;
        }

        /**
         * Makes the port configurable: changes written to it wait for ACTIVATE_CHANGES or WARMSTART and are then handed
         * to the store. Without a store every property is read-only whatever the write policy says.
         *
         * @param store the store
         * @return this builder
         */
        public Builder store(ScPortStore store) {
            this.store = Objects.requireNonNull(store, "store");
            return this;
        }

        /**
         * Makes the description of the port.
         *
         * @return the description
         * @throws IllegalStateException if {@link #certificateFiles(int)} was not called
         */
        public ScNetworkPort build() {
            if (certificateFiles < 0) {
                throw new IllegalStateException("certificateFiles(..) is required: the standard requires the port's "
                        + "certificate files");
            }
            return new ScNetworkPort(this);
        }
    }
}
