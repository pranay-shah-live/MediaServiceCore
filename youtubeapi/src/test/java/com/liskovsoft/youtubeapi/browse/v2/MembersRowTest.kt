package com.liskovsoft.youtubeapi.browse.v2

import org.junit.Assert.assertEquals
import org.junit.Test

class MembersRowTest {
    private val web = listOf("a", "m1", "b", "c", "m2", "d", "e", "f")

    @Test
    fun theVideosRowMissingMembersUploadsIsPicked() {
        val popular = listOf("x", "y", "c", "z")
        val videos = listOf("a", "b", "c", "d")
        assertEquals(1, membersRow(listOf(popular, videos), web))
    }

    @Test
    fun aRowLackingNothingStays() {
        assertEquals(-1, membersRow(listOf(listOf("a", "m1", "b", "c")), web))
    }

    @Test
    fun noRowLikeWebStays() {
        assertEquals(-1, membersRow(listOf(listOf("x", "y", "z", "a")), web))
    }
}
