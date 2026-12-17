package com.atom13.soundcutter

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelsTest {
    @Test fun playbackTimeUsesHours() {
        assertEquals("00:00", timeLabel(-1))
        assertEquals("59:59", timeLabel(3_599_999_999))
        assertEquals("1:00:00", timeLabel(3_600_000_000))
    }

    @Test fun exportedNamesKeepTotalMinutes() {
        assertEquals("59.55-60.05.m4a", rangeFileName(3_595_000_000, 3_605_000_000))
    }
}
