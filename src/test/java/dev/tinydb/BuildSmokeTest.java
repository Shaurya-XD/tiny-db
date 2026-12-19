package dev.tinydb;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class BuildSmokeTest {

  @Test
  void runsJUnitTest() {
    // Confirm that Maven discovers this test and runs its assertion.
    assertEquals(5, 2 + 3);
  }
}
