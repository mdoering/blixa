package org.catalogueoflife.editor.coldp.imprt;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ParentCycleTest {

  @Test
  void anOrdinaryTreeHasNoCycle() {
    assertThat(ImportRunService.cycleBreakers(Map.of())).isEmpty();
    assertThat(ImportRunService.cycleBreakers(Map.of(2, 1, 3, 1, 4, 2, 5, 4))).isEmpty();
  }

  @Test
  void breaksEachCycleOnceAtItsFirstRow() {
    Map<Integer, Integer> parentOf = new HashMap<>(Map.of(
        4, 6, 6, 5, 5, 4,     // three taxa in a ring
        1, 5, 2, 1,           // hanging off it with lower ids: not part of the cycle
        9, 8, 8, 9));         // a second ring
    parentOf.put(20, 10);     // an ordinary branch
    assertThat(ImportRunService.cycleBreakers(parentOf)).containsExactlyInAnyOrder(4, 8);
  }

  @Test
  void copesWithAVeryDeepChain() {
    Map<Integer, Integer> parentOf = new HashMap<>();
    for (int i = 2; i <= 200_000; i++) {
      parentOf.put(i, i - 1);
    }
    assertThat(ImportRunService.cycleBreakers(parentOf)).isEmpty();
    parentOf.put(1, 200_000);
    assertThat(ImportRunService.cycleBreakers(parentOf)).containsExactly(1);
  }
}
