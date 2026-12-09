// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The licence texts travel with the plugin: its own, the licence of what is shaded in, and the notice. */
class LicenceTest {
  /** A file of this plugin's own classes (the built classes, or its jar), not another library's. */
  static String resource(String name) throws Exception {
    java.nio.file.Path root = java.nio.file.Path.of(Supabase.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    if (java.nio.file.Files.isDirectory(root)) {
      return java.nio.file.Files.readString(root.resolve(name));
    }
    try (var zip = new java.util.zip.ZipFile(root.toFile())) {
      var entry = zip.getEntry(name);
      assertThat(entry).as(name).isNotNull();
      return new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void theLicenceAndTheNoticeAreInTheJar() throws Exception {
    assertThat(resource("META-INF/LICENSE")).contains("Apache License").contains("Version 2.0");
    assertThat(resource("META-INF/LICENSES/Apache-2.0.txt")).isEqualTo(resource("META-INF/LICENSE"));
    String notice = resource("META-INF/NOTICE");
    assertThat(notice).contains("Copyright 2026 Luumo Factory Limited").contains("modcron-plugin-kit").contains("Apache License 2.0");
  }
}
