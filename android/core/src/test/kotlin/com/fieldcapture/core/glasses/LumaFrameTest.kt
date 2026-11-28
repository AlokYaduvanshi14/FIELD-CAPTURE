package com.fieldcapture.core.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LumaFrameTest {
  @Test
  fun acceptsBufferMatchingDimensions() {
    val frame = LumaFrame(4, 2, ByteArray(8), timestampUs = 0)
    assertEquals(8, frame.luma.size)
  }

  @Test
  fun rejectsBufferThatIncludesChromaPlanes() {
    // A full YUV420 buffer is 1.5x the luma size; callers must slice the Y plane first.
    assertThrows(IllegalArgumentException::class.java) {
      LumaFrame(4, 2, ByteArray(12), timestampUs = 0)
    }
  }

  @Test
  fun rejectsZeroDimensions() {
    assertThrows(IllegalArgumentException::class.java) { LumaFrame(0, 2, ByteArray(0), 0) }
  }
}
