package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalPathSourceTest {

    @Test
    void resolvesToTheGivenDirectoryUnchanged(@TempDir Path dir) throws Exception {
        LocalPathSource source = new LocalPathSource(dir);
        assertThat(source.resolveLocalDirectory()).isEqualTo(dir);
    }

    @Test
    void identifierForPrefixesWithLocalAndNormalizesThePath(@TempDir Path dir) {
        String identifier = LocalPathSource.identifierFor(dir);
        assertThat(identifier).startsWith("local:").contains(dir.toAbsolutePath().normalize().toString());
    }
}
