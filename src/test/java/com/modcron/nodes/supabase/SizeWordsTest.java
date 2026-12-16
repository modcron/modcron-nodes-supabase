package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** A size in words: exact bytes below 1 KB, KB below 1 MB, else MB (1 MB is 1,048,576 bytes), never MiB. */
class SizeWordsTest {

  @Test
  void bytesBelowOneKilobyteAreExact() {
    assertThat(Support.mb(0)).isEqualTo("0 bytes");
    assertThat(Support.mb(1)).isEqualTo("1 byte");
    assertThat(Support.mb(700)).isEqualTo("700 bytes");
    assertThat(Support.mb(1023)).isEqualTo("1023 bytes");
  }

  @Test
  void largerSizesAreInMegabytes() {
    assertThat(Support.mb(1024 * 1024)).isEqualTo("1 MB");
    assertThat(Support.mb(8L * 1024 * 1024)).isEqualTo("8 MB");
    assertThat(Support.mb(1_363_149)).isEqualTo("1.3 MB");
    assertThat(Support.mb(2048)).isEqualTo("2 KB");
    assertThat(Support.mb(1536)).isEqualTo("1.5 KB");
    assertThat(Support.mb(1024L * 1024 - 1)).doesNotContain("MiB").endsWith("KB");
  }
}
