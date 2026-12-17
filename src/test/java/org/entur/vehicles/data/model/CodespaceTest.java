package org.entur.vehicles.data.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CodespaceTest {

    /** Cached for an hour after its last use, without a limit: clients could fill the heap */
    @Test
    void aClientsCodespaceIsNotCached() {
        Codespace fromClient = Codespace.uncached("CLIENT");

        assertThat(Codespace.getCodespace("CLIENT")).isNotSameAs(fromClient);
        assertThat(Codespace.uncached("CLIENT")).isNotSameAs(fromClient);
        assertThat(fromClient.matches(Codespace.getCodespace("CLIENT"))).isTrue();
        assertThat(fromClient).isEqualTo(Codespace.getCodespace("CLIENT"));
    }
}
