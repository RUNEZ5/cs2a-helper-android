package ru.cs2a.helper

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.cs2a.helper.update.UpdateManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateManagerTest {
    @Test fun currentVersionIsNotANetworkFailure() {
        val result = UpdateManager.parseRelease("""{"tag_name":"v182"}""", 182)
        assertFalse(result.failed)
        assertNull(result.info)
    }

    @Test fun malformedResponseIsAFailure() {
        assertTrue(UpdateManager.parseRelease("not json", 181).failed)
        assertTrue(UpdateManager.parseRelease("""{"tag_name":"unknown"}""", 181).failed)
    }

    @Test fun missingApkIsAFailure() {
        assertTrue(UpdateManager.parseRelease("""{"tag_name":"v182","assets":[]}""", 181).failed)
    }

    @Test fun acceptsOnlyApkFromThisRelease() {
        val valid = "https://github.com/RUNEZ5/cs2a-helper-android/releases/download/v182/app.apk"
        fun response(url: String) = """{"tag_name":"v182","assets":[{"name":"app.apk","browser_download_url":"$url"}]}"""
        assertEquals(182, UpdateManager.parseRelease(response(valid), 181).info?.versionCode)
        assertTrue(UpdateManager.parseRelease(response("https://example.com/app.apk"), 181).failed)
        assertTrue(UpdateManager.parseRelease(response(valid.replace("v182/", "v180/")), 181).failed)
    }
}
