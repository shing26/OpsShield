package com.opspilot.retrieval;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** S3 时效判定的边界锁（AC7）：缺失/非法/未来一律 unknown，阈值边界含等号。 */
class CitationFreshnessTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);
    private static final int DAYS = 180;

    @Test
    void missingOrBlankIsUnknown() {
        assertEquals("unknown", CitationFreshness.classify(null, TODAY, DAYS));
        assertEquals("unknown", CitationFreshness.classify("", TODAY, DAYS));
        assertEquals("unknown", CitationFreshness.classify("   ", TODAY, DAYS));
    }

    @Test
    void invalidDatesAreUnknown() {
        assertEquals("unknown", CitationFreshness.classify("2026-02-30", TODAY, DAYS));
        assertEquals("unknown", CitationFreshness.classify("2026-9-6", TODAY, DAYS));
        assertEquals("unknown", CitationFreshness.classify("yesterday", TODAY, DAYS));
    }

    @Test
    void futureDateIsUnknownNotFresh() {
        assertEquals("unknown", CitationFreshness.classify("2026-11-26", TODAY, DAYS),
                "未来日期是数据错误，不能伪装成最新");
    }

    @Test
    void thresholdBoundaryIsInclusive() {
        assertEquals("fresh", CitationFreshness.classify("2026-05-29", TODAY, DAYS), "恰好 180 天仍新鲜");
        assertEquals("stale", CitationFreshness.classify("2026-05-28", TODAY, DAYS), "181 天判过期");
    }

    @Test
    void todayIsAlwaysFresh() {
        assertEquals("fresh", CitationFreshness.classify("2026-11-25", TODAY, 0));
        assertEquals("stale", CitationFreshness.classify("2026-11-24", TODAY, 0));
    }

    // ───────────── K2 / ADR-0052：降权因子必须复用同一 classify 判据 ─────────────

    private static final double STALE_FACTOR = 0.90;
    private static final double UNKNOWN_FACTOR = 0.97;

    private static double factor(String reviewedAt, int days) {
        return CitationFreshness.rankFactor(reviewedAt, TODAY, days, STALE_FACTOR, UNKNOWN_FACTOR);
    }

    @Test
    void rankFactorIsOneForFreshAndConfiguredForStale() {
        assertEquals(1.0, factor("2026-11-25", DAYS), "今天审查 = fresh = 1.0");
        assertEquals(1.0, factor("2026-05-29", DAYS), "恰好 180 天仍 fresh = 1.0");
        assertEquals(0.90, factor("2026-05-28", DAYS), "181 天 = stale = 配置因子");
        assertEquals(0.90, factor("2026-11-24", 0), "阈值 0 时昨天即 stale");
    }

    @Test
    void rankFactorUnknownForMissingInvalidFutureAndNegativeThreshold() {
        assertEquals(0.97, factor(null, DAYS), "缺失 reviewed_at 必须走 unknown，不能默认 fresh");
        assertEquals(0.97, factor("", DAYS));
        assertEquals(0.97, factor("   ", DAYS));
        assertEquals(0.97, factor("2026-02-30", DAYS), "非法日期 = unknown");
        assertEquals(0.97, factor("yesterday", DAYS));
        assertEquals(0.97, factor("2026-11-26", DAYS), "未来日期 = unknown");
        assertEquals(0.97, factor("2026-11-25", -1), "负阈值 = unknown（与 classify 同口径）");
    }

    @Test
    void rankFactorNeverDisagreesWithClassify() {
        String[] dates = {null, "", "2026-02-30", "2026-11-26", "2026-11-25",
                "2026-05-29", "2026-05-28", "2020-01-01"};
        for (String d : dates) {
            String cls = CitationFreshness.classify(d, TODAY, DAYS);
            double expected = switch (cls) {
                case CitationFreshness.FRESH -> 1.0;
                case CitationFreshness.STALE -> STALE_FACTOR;
                default -> UNKNOWN_FACTOR;
            };
            assertEquals(expected, factor(d, DAYS), "classify=" + cls + " date=" + d);
        }
    }
}
