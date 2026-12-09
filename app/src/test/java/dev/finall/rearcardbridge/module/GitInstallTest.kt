package dev.finall.rearcardbridge.module

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GitInstallTest {
    @Test
    fun `github url variants`() {
        assertEquals(
            "https://codeload.github.com/owner/repo/zip/refs/heads/main",
            GitInstall.parseRepoUrl("https://github.com/owner/repo", null).archiveUrl,
        )
        assertEquals(
            "https://codeload.github.com/owner/repo/zip/refs/heads/main",
            GitInstall.parseRepoUrl("https://github.com/owner/repo.git", null).archiveUrl,
        )
        assertEquals(
            "https://codeload.github.com/owner/repo/zip/refs/heads/dev",
            GitInstall.parseRepoUrl("https://github.com/owner/repo/tree/dev", null).archiveUrl,
        )
        assertEquals(
            "https://codeload.github.com/owner/repo/zip/refs/heads/feature",
            GitInstall.parseRepoUrl("https://github.com/owner/repo/tree/dev", "feature").archiveUrl,
        )
    }

    @Test
    fun `subdirectory tree url and stored source roundtrip`() {
        val repo = GitInstall.parseRepoUrl("https://github.com/owner/repo/tree/main/t3code", null)
        assertEquals("https://codeload.github.com/owner/repo/zip/refs/heads/main", repo.archiveUrl)
        assertEquals("t3code", repo.subPath)
        assertEquals("github.com/owner/repo@main#t3code", repo.display)
        assertEquals("https://github.com/owner/repo/tree/main/t3code" to "main", GitInstall.parseStoredSource(repo.display))

        val nested = GitInstall.parseRepoUrl("https://gitlab.com/owner/repo/-/tree/dev/cards/t3", null)
        assertEquals("https://gitlab.com/owner/repo/-/archive/dev/repo-dev.zip", nested.archiveUrl)
        assertEquals("cards/t3", nested.subPath)
        assertEquals("gitlab.com/owner/repo@dev#cards/t3", nested.display)

        val root = GitInstall.parseRepoUrl("https://github.com/owner/repo", null)
        assertNull(root.subPath)
        assertEquals("https://github.com/owner/repo" to "main", GitInstall.parseStoredSource(root.display))
    }

    @Test
    fun `stripTopLevel extracts subdirectory and rejects missing subdirectory`() {
        val archive = File.createTempFile("git-sub-", ".zip")
        val outDir = File.createTempFile("git-sub-out-", "")
        try {
            outDir.delete()
            outDir.mkdirs()
            ZipOutputStream(archive.outputStream()).use { zip ->
                for (name in listOf(
                    "repo-main/module.json",
                    "repo-main/t3code/module.json",
                    "repo-main/t3code/card/main.js",
                )) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(name.toByteArray())
                    zip.closeEntry()
                }
            }
            GitInstall.stripTopLevel(archive, outDir, "t3code")
            assertEquals("repo-main/t3code/module.json", File(outDir, "module.json").readText())
            assertEquals("repo-main/t3code/card/main.js", File(outDir, "card/main.js").readText())

            val missingDir = File.createTempFile("git-sub-missing-", "")
            missingDir.delete()
            missingDir.mkdirs()
            try {
                assertThrows(IllegalArgumentException::class.java) {
                    GitInstall.stripTopLevel(archive, missingDir, "nonexistent")
                }
            } finally {
                missingDir.deleteRecursively()
            }
        } finally {
            archive.delete()
            outDir.deleteRecursively()
        }
    }

    @Test
    fun `gitlab url`() {
        assertEquals(
            "https://gitlab.com/owner/repo/-/archive/main/repo-main.zip",
            GitInstall.parseRepoUrl("https://gitlab.com/owner/repo", null).archiveUrl,
        )
    }

    @Test
    fun `gitee url`() {
        assertEquals(
            "https://gitee.com/owner/repo/repository/archive/main.zip",
            GitInstall.parseRepoUrl("https://gitee.com/owner/repo", null).archiveUrl,
        )
    }

    @Test
    fun `unsupported hosts are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            GitInstall.parseRepoUrl("https://example.com/owner/repo", null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GitInstall.parseRepoUrl("not a url", null)
        }
        assertTrue(GitInstall.parseStoredSource("github.com/owner/repo@main").second == "main")
    }
}
