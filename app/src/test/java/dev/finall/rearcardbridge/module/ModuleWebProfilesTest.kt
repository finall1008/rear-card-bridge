package dev.finall.rearcardbridge.module

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleWebProfilesTest {
    private class FakeBackend(
        initialProfiles: Collection<String> = emptyList(),
        private val deleteHandler: (String, MutableSet<String>) -> Boolean = { name, existing ->
            existing.remove(name)
        },
    ) : ProfileBackend {
        val profiles = initialProfiles.toMutableSet()
        val deletedCalls = mutableListOf<String>()
        val wiped = mutableListOf<String>()

        override fun profileNames(): Collection<String> = profiles.toList()

        override fun deleteProfile(name: String): Boolean {
            deletedCalls.add(name)
            return deleteHandler(name, profiles)
        }

        override suspend fun wipeProfileData(name: String) {
            wiped.add(name)
        }
    }

    private class FakeQueue(initial: Set<String> = emptySet()) : PendingProfileQueue {
        val items = LinkedHashSet(initial)

        override fun read(): Set<String> = items.toSet()

        override fun write(names: Set<String>) {
            items.clear()
            items.addAll(names)
        }

        override fun add(name: String) {
            items.add(name)
        }

        override fun remove(name: String) {
            items.remove(name)
        }
    }

    @Test
    fun `deletes unused profile immediately without wiping or queuing`() = runBlocking {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend(listOf(name))
        val queue = FakeQueue(setOf(name, "module:other"))

        val removed = removeProfile(name, backend, queue)

        assertTrue(removed)
        assertEquals(listOf(name), backend.deletedCalls)
        assertTrue(backend.wiped.isEmpty())
        assertFalse(name in backend.profiles)
        assertEquals(setOf("module:other"), queue.read())
    }

    @Test
    fun `treats missing profile as removed and clears pending queue`() = runBlocking {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend()
        val queue = FakeQueue(setOf(name))

        val removed = removeProfile(name, backend, queue)

        assertTrue(removed)
        assertTrue(backend.deletedCalls.isEmpty())
        assertTrue(backend.wiped.isEmpty())
        assertTrue(queue.read().isEmpty())
    }

    @Test
    fun `wipes data and queues deletion when deleteProfile throws in-use exception`() = runBlocking {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend(listOf(name)) { profileName, _ ->
            throw IllegalStateException("Cannot delete in-use profile $profileName")
        }
        val queue = FakeQueue()

        val removed = removeProfile(name, backend, queue)

        assertFalse(removed)
        assertEquals(listOf(name), backend.deletedCalls)
        assertEquals(listOf(name), backend.wiped)
        assertEquals(setOf(name), queue.read())
    }

    @Test
    fun `wipes data and queues deletion when deleteProfile returns false`() = runBlocking {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend(listOf(name)) { _, _ -> false }
        val queue = FakeQueue()

        val removed = removeProfile(name, backend, queue)

        assertFalse(removed)
        assertEquals(listOf(name), backend.wiped)
        assertEquals(setOf(name), queue.read())
    }

    @Test
    fun `pruneProfiles deletes deferred uninstalled profile and clears queue`() {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend(listOf(name, "module:dev.finall.t3usage"))
        val queue = FakeQueue(setOf(name))

        pruneProfiles(backend, queue, installedProfileNames = setOf("module:dev.finall.t3usage"))

        assertEquals(listOf(name), backend.deletedCalls)
        assertFalse(name in backend.profiles)
        assertTrue("module:dev.finall.t3usage" in backend.profiles)
        assertTrue(queue.read().isEmpty())
    }

    @Test
    fun `pruneProfiles skips reinstalled module and drops it from queue`() {
        val name = "module:dev.finall.aitoken"
        val backend = FakeBackend(listOf(name))
        val queue = FakeQueue(setOf(name))

        pruneProfiles(backend, queue, installedProfileNames = setOf(name))

        assertTrue(backend.deletedCalls.isEmpty())
        assertTrue(name in backend.profiles)
        assertTrue(queue.read().isEmpty())
    }

    @Test
    fun `pruneProfiles keeps in-use profile and drops missing profiles`() {
        val stuck = "module:dev.finall.aitoken"
        val missing = "module:dev.finall.removed"
        val done = "module:dev.finall.text"
        val backend = FakeBackend(listOf(stuck, done)) { profileName, existing ->
            if (profileName == stuck) throw IllegalStateException("Cannot delete in-use profile $profileName")
            existing.remove(profileName)
        }
        val queue = FakeQueue(setOf(stuck, missing, done))

        pruneProfiles(backend, queue, installedProfileNames = emptySet())

        assertEquals(setOf(stuck), queue.read())
        assertEquals(setOf(stuck), backend.profiles)
    }
}
