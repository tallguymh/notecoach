package com.notecoach.app.data

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Song ids ultimately come from the (user-configurable) server, so every
 * repository path must reject anything that could escape its directory.
 */
class ReferenceRepositoryIdTest {

    private fun repo(): Pair<ReferenceRepository, java.io.File> {
        val dir = Files.createTempDirectory("notecoach-repo").toFile()
        return ReferenceRepository(dir) to dir
    }

    private fun score(title: String) = ReferenceScore(
        title, 100, listOf(NoteEvent(60, 0.0, 600.0)),
    )

    @Test
    fun validIdsRoundTrip() {
        val (r, _) = repo()
        val id = r.save(score("ok"))
        assertTrue(r.has(id))
        assertTrue(r.load(id).title == "ok")
        r.setFavorite(id, true)
        assertTrue(r.isFavorite(id))
        r.clearCloud(id)
        r.delete(id)
        assertFalse(r.has(id))
        assertFalse(r.isFavorite(id))
    }

    @Test
    fun traversalIdsCannotEscapeTheDirectory() {
        val (r, dir) = repo()
        val evil = "../../evil"
        // None of these may touch files outside the repository directory.
        assertFalse(r.has(evil))
        assertFalse(r.isCloud(evil))
        assertFalse(r.isFavorite(evil))
        r.clearCloud(evil)
        r.setFavorite(evil, true)
        r.delete(evil)
        assertTrue("no marker may be created for a hostile id",
            dir.walkTopDown().none { it.name.contains("evil") })
        val outside = dir.parentFile.resolve("evil.json")
        assertFalse("nothing may be written outside the repository", outside.exists())
    }

    @Test
    fun weirdButHarmlessIdsAreRejectedWithoutThrowing() {
        val (r, _) = repo()
        for (id in listOf("", "a/b", "a\\b", " ", "..", "with space", "${'$'}{}")) {
            r.delete(id)
            r.setFavorite(id, true)
            r.clearCloud(id)
            assertFalse(r.has(id))
            assertFalse(r.isCloud(id))
            assertFalse(r.isFavorite(id))
        }
    }
}
