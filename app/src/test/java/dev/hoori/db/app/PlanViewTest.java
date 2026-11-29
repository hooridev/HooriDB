package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The inspector's estimate accuracy. */
class PlanViewTest {

  /** Rows per loop are compared unrounded: 0.1 actual against 1 estimated is ten times off. */
  @Test
  void anEstimateIsComparedWithTheUnroundedRowsPerLoop() {
    assertEquals("10.0× overestimated", PlanView.estimateAccuracy(1, 0.1));
    assertEquals("Accurate", PlanView.estimateAccuracy(1, 0));
    assertEquals("Exact", PlanView.estimateAccuracy(5, 5));
  }
}
