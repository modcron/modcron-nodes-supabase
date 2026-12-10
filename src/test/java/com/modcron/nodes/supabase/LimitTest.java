// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it), at
 * once, a select of 10,000 wide rows (refused for its size), a select within it, and a download of
 * a 5 MiB file, end in a result or a refusal in words, never an exit.
 */
class LimitTest {

  @Test
  void twoSelectsAtTheirLimitAndADownloadAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoDownloadsOfFiftyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoDownloads.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoInsertsWhoseRowsComeBackAtOnceOnA128MbHeapNeverSayTryAgainAfterTheSend() throws Exception {
    SmallHeap.Result r = SmallHeap.run(InsertAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoSelectsJustUnderTheCapAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoSelectsAtTheCap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoSelectsOfWhatTheShareHoldsAloneAtOnceOnA128MbHeapGiveOneAndTheOtherOrWords() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoSelectsAtTheCap.class, "share");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
