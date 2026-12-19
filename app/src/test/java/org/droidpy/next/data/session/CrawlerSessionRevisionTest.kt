package org.droidpy.next.data.session

import org.junit.Assert.assertEquals
import org.junit.Test

class CrawlerSessionRevisionTest {
    @Test
    fun cookieHeaderParserPreservesDuplicateNamesAndEqualsInValues() {
        val parsed = parseCrawlerCookieHeader(
            "sid=private-path; token=a=b=c; sid=root-path; malformed; =empty"
        )

        assertEquals(
            listOf(
                CrawlerCookiePair("sid", "private-path"),
                CrawlerCookiePair("token", "a=b=c"),
                CrawlerCookiePair("sid", "root-path")
            ),
            parsed
        )
    }

    @Test
    fun cookieHeaderParserReturnsEmptyListForBlankHeader() {
        assertEquals(emptyList<CrawlerCookiePair>(), parseCrawlerCookieHeader("  "))
    }

    @Test
    fun crawlerSessionsExpireAfterExactlySevenDays() {
        val savedAt = 1_700_000_000_000L

        assert(!isCrawlerSessionExpired(savedAt, savedAt + CRAWLER_SESSION_TTL_MILLIS - 1L))
        assert(isCrawlerSessionExpired(savedAt, savedAt + CRAWLER_SESSION_TTL_MILLIS))
        assert(isCrawlerSessionExpired(0L, savedAt))
        assert(!isCrawlerSessionExpired(savedAt, savedAt - 1L))
        assertEquals(CRAWLER_SESSION_TTL_MILLIS, crawlerSessionExpiryDelayMillis(savedAt, savedAt))
        assertEquals(1L, crawlerSessionExpiryDelayMillis(savedAt, savedAt + CRAWLER_SESSION_TTL_MILLIS - 1L))
        assertEquals(0L, crawlerSessionExpiryDelayMillis(savedAt, savedAt + CRAWLER_SESSION_TTL_MILLIS))
    }

    @Test
    fun clearAllRevisionExceedsEveryPreviouslyObservableHostRevision() {
        val beforeGlobal = 0L
        val hostRevisions = listOf(1L, 0L, 7L, 3L)

        val afterClear = nextCrawlerSessionGlobalRevision(beforeGlobal, hostRevisions)

        assertEquals(8L, afterClear)
        hostRevisions.forEach { oldHostRevision ->
            assert(afterClear > beforeGlobal + oldHostRevision)
        }
    }

    @Test
    fun clearAllRevisionAccountsForExistingGlobalRevision() {
        val beforeGlobal = 12L
        val hostRevisions = listOf(1L, 4L, 2L)

        val afterClear = nextCrawlerSessionGlobalRevision(beforeGlobal, hostRevisions)

        assertEquals(17L, afterClear)
        hostRevisions.forEach { oldHostRevision ->
            assert(afterClear > beforeGlobal + oldHostRevision)
        }
    }

    @Test
    fun clearAllWithoutSavedHostsStillAdvancesGlobalRevision() {
        assertEquals(1L, nextCrawlerSessionGlobalRevision(0L, emptyList()))
        assertEquals(10L, nextCrawlerSessionGlobalRevision(9L, emptyList()))
    }
}
