package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MonitorGridsTest {

  @Test
  void aWholeNumberIsGroupedAndAnythingElseStaysAsItIs() {
    assertEquals("1,234,567", MonitorGrids.grouped("1234567"));
    assertEquals("-12", MonitorGrids.grouped("-12"));
    assertEquals("12.5", MonitorGrids.grouped("12.5"));
    assertEquals("ON", MonitorGrids.grouped("ON"));
    assertEquals("", MonitorGrids.grouped(""));
  }
}
