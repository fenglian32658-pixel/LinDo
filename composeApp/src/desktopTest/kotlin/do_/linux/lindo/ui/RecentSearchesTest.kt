package do_.linux.lindo.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecentSearchesTest {
    @Test
    fun restoresBoundedKeywordsAndDeletesOnlyFromTheSelectedAccount() {
        var saved = ""
        RecentSearches.restore(null)
        RecentSearches.onPersist = { saved = it }
        try {
            repeat(25) { RecentSearches.record("user:a", "query$it") }
            RecentSearches.record("user:a", " Query15 ")
            RecentSearches.record("guest", "另一条")
            val serialized = saved
            RecentSearches.restore(null)
            RecentSearches.restore(serialized)
            assertEquals(20, RecentSearches.entries("user:a").size)
            assertEquals(listOf("Query15", "query24"), RecentSearches.entries("user:a").take(2))
            RecentSearches.remove("user:a", "Query15")
            assertEquals("query24", RecentSearches.entries("user:a").first())
            RecentSearches.clear("user:a")
            RecentSearches.restore(saved)
            assertTrue(RecentSearches.entries("user:a").isEmpty())
            assertEquals(listOf("另一条"), RecentSearches.entries("guest"))
        } finally {
            RecentSearches.onPersist = null
            RecentSearches.restore(null)
        }
    }
}
