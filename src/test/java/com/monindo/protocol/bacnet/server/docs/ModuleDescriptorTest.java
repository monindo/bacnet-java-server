package com.monindo.protocol.bacnet.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.docs.ModuleChecks;
import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The JPMS boundary of bacnet-server: only the server API package is exported, nothing is opened, and the module requires
 * only java.base and (transitively) the common module.
 */
class ModuleDescriptorTest {

    @Test
    void onlyTheApiIsExported() throws IOException {
        ModuleDescriptor d = ModuleChecks.descriptor("com.monindo.protocol.bacnet.server");
        assertThat(ModuleChecks.exports(d)).isEqualTo(Map.of("com.monindo.protocol.bacnet.server", Set.of()));
        ModuleChecks.closedAndPackagesComplete(d, Set.of("java.base", "com.monindo.protocol.bacnet.common"));
        assertThat(d.requires()).anySatisfy(q -> {
            assertThat(q.name()).isEqualTo("com.monindo.protocol.bacnet.common");
            assertThat(q.modifiers()).contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE);
        });
    }
}
