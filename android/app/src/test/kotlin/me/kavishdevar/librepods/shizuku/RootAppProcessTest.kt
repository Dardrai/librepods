package me.kavishdevar.librepods.shizuku

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class RootAppProcessTest {
    class MediaManager
    class MediaInitializer {
        companion object {
            var current: MediaManager? = null
            var writes = 0
            @JvmStatic fun getMediaServiceManager(): MediaManager? = current
            @JvmStatic fun setMediaServiceManager(value: MediaManager) { writes++; current = value }
        }
    }
    class IgnoredMediaInitializer {
        companion object {
            @JvmStatic fun getMediaServiceManager(): MediaManager? = null
            @JvmStatic fun setMediaServiceManager(value: MediaManager) = Unit
        }
    }
    class WrongMediaInitializer {
        companion object {
            @JvmStatic fun getMediaServiceManager(): String = "wrong layout"
        }
    }

    @Test fun rootAndAuthorizedShellInitializeOnlyTheMissingMediaManager() {
        try {
            for (uid in listOf(0, 2000)) {
                MediaInitializer.current = null; MediaInitializer.writes = 0
                RootAppProcess.prepareMedia(uid, MediaInitializer::class.java, MediaManager::class.java)
                val initialized = MediaInitializer.current
                assertNotNull(initialized); assertEquals(1, MediaInitializer.writes)
                RootAppProcess.prepareMedia(uid, MediaInitializer::class.java, MediaManager::class.java)
                assertSame(initialized, MediaInitializer.current); assertEquals(1, MediaInitializer.writes)
            }
        } finally { MediaInitializer.current = null; MediaInitializer.writes = 0 }
    }

    @Test fun anExistingMediaManagerIsNeverReplaced() {
        val initialized = MediaManager()
        try {
            MediaInitializer.current = initialized; MediaInitializer.writes = 0
            RootAppProcess.prepareMedia(0, MediaInitializer::class.java, MediaManager::class.java)
            assertSame(initialized, MediaInitializer.current); assertEquals(0, MediaInitializer.writes)
        } finally { MediaInitializer.current = null; MediaInitializer.writes = 0 }
    }

    @Test fun missingReadbackAndWrongMediaLayoutsFailAtTheFixedCompatibilityBoundary() {
        for (type in listOf(IgnoredMediaInitializer::class.java, WrongMediaInitializer::class.java)) {
            val failure = assertThrows(MediaRuntimeUnavailableException::class.java) {
                RootAppProcess.prepareMedia(0, type, MediaManager::class.java)
            }
            assertEquals("Media session runtime is unavailable", failure.message)
        }
    }

    @Test fun anOrdinaryAppOrSystemServerCannotInitializeTheMediaRuntime() {
        try {
            MediaInitializer.current = null; MediaInitializer.writes = 0
            for (uid in listOf(1000, 10412)) assertThrows(SecurityException::class.java) {
                RootAppProcess.prepareMedia(uid, MediaInitializer::class.java, MediaManager::class.java)
            }
            assertNull(MediaInitializer.current); assertEquals(0, MediaInitializer.writes)
        } finally { MediaInitializer.current = null; MediaInitializer.writes = 0 }
    }
}
