// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import java.time.Duration;

/** Waiting, in real time. */
final class Rounds {
  private Rounds() {}

  /** Waits, in real time, until done; at most 20 s. */
  static void until(java.util.function.BooleanSupplier done) {
    long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("Not done within 20 s");
      }
      sleep(10);
    }
  }

  static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}

