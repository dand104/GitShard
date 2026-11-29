package io.gitshard.gitshard.data

import io.gitshard.gitshard.data.db.FtsQueryBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FtsQueryBuilderTest {

    @Test
    fun `lowercases tokens sanitizes punctuation and preserves unicode`() {
        assertEquals(
            "café* room* 2026*",
            FtsQueryBuilder.buildPrefixQuery("Café: \"Room\" (2026)!"),
        )
        assertEquals("foo* bar*", FtsQueryBuilder.buildPrefixQuery("foo-bar"))
        assertEquals("gitshard* fts4*", FtsQueryBuilder.buildPrefixQuery("  GitShard   FTS4  "))
    }

    @Test
    fun `neutralizes uppercase SQLite FTS4 boolean and proximity operators`() {
        assertEquals(
            "android* or* kotlin* and* not* near* 3*",
            FtsQueryBuilder.buildPrefixQuery("Android OR Kotlin AND NOT NEAR/3"),
        )
        assertEquals("or*", FtsQueryBuilder.buildPrefixQuery("OR"))
        assertEquals("not*", FtsQueryBuilder.buildPrefixQuery("NOT"))
    }

    @Test
    fun `returns null when query has no searchable tokens`() {
        assertNull(FtsQueryBuilder.buildPrefixQuery(""))
        assertNull(FtsQueryBuilder.buildPrefixQuery("   --- \"()\" * : "))
    }
}
