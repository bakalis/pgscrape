package com.bakalis.pgscrape.structure;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.catalog.ObjectId;
import org.junit.jupiter.api.Test;

class ArchiveEntryTest {
  @Test
  void readsTypesAndDependencies() {
    var entries =
        ArchiveEntry.parse(
            """
            ;
            ; Archive created at 2026-12-29
            225; 1259 16555 TABLE app t postgres
            ;\tdepends on: 945 301
            3501; 0 0 TABLE ATTACH app part1 postgres
            ;\tdepends on: 229 228
            3524; 2606 16572 FK CONSTRAINT app c c_fkey postgres
            77; 9999 16999 PROPERTY GRAPH app g postgres
            """);
    assertThat(entries)
        .extracting(ArchiveEntry::type)
        .containsExactly("TABLE", "TABLE ATTACH", "FK CONSTRAINT", "PROPERTY GRAPH");
    assertThat(entries.getFirst().object()).isEqualTo(new ObjectId(1259, 16555));
    assertThat(entries.getFirst().dependsOn()).containsExactly(945, 301);
    assertThat(entries.get(2).dependsOn()).isEmpty();
    assertThat(entries).extracting(ArchiveEntry::known).containsExactly(true, true, true, false);
  }
}
