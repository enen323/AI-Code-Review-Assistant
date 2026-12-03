package com.ai.code.review.tool;

import com.ai.code.review.contract.ReviewSeverity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link SeverityMapper}: the fixed SpotBugs/Checkstyle severity mapping.
 */
class SeverityMapperTest {

    @Test
    void mapsSpotBugsPriorities() {
        assertEquals(ReviewSeverity.CRITICAL, SeverityMapper.forSpotBugsPriority("1"));
        assertEquals(ReviewSeverity.MAJOR, SeverityMapper.forSpotBugsPriority("2"));
        assertEquals(ReviewSeverity.MINOR, SeverityMapper.forSpotBugsPriority("3"));
    }

    @Test
    void mapsUnknownSpotBugsPriorityToInfo() {
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forSpotBugsPriority("4"));
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forSpotBugsPriority("high"));
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forSpotBugsPriority(null));
    }

    @Test
    void mapsCheckstyleSeverities() {
        assertEquals(ReviewSeverity.MAJOR, SeverityMapper.forCheckstyleSeverity("error"));
        assertEquals(ReviewSeverity.MINOR, SeverityMapper.forCheckstyleSeverity("warning"));
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forCheckstyleSeverity("info"));
    }

    @Test
    void mapsUnknownCheckstyleSeverityToInfo() {
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forCheckstyleSeverity("ignore"));
        assertEquals(ReviewSeverity.INFO, SeverityMapper.forCheckstyleSeverity(null));
    }
}
