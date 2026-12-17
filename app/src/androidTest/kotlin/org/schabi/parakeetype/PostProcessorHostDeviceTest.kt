package org.schabi.parakeetype

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.parakeetype.postprocess.PostProcessorHost
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.preferences.AppPreferences

/**
 * End-to-end check of [PostProcessorHost] with an installed post-processing model (skipped
 * without one): whitelist, cue filter, model resolution and load, generation and the
 * self-correction guard. Run with the app stopped (it uses the app's DataStore from the test process):
 *
 *   adb -s emulator-5554 shell am force-stop org.schabi.parakeetype
 *   ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.class=org.schabi.parakeetype.PostProcessorHostDeviceTest
 */
@RunWith(AndroidJUnit4::class)
class PostProcessorHostDeviceTest {

    @Test
    fun foldsSelfCorrectionForWhitelistedAppOnly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(ModelRegistry.postProcessing.any { ModelStorageManager.isModelReady(context, it) })
        val prefs = AppPreferences(context)
        val wasEnabled = prefs.llmPostprocessEnabled.first()
        val hadApp = TEST_PACKAGE in prefs.llmPostprocessApps.first()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = PostProcessorHost(context, scope)
        try {
            prefs.setLlmPostprocessEnabled(true)
            prefs.setLlmPostprocessApp(TEST_PACKAGE, true)
            assertTrue(host.appliesTo(TEST_PACKAGE))
            assertFalse(host.appliesTo("org.example.other"))

            // No correction word: kept without running the model.
            assertNull(host.process("I have a meeting with the doctor tomorrow at three. Can you remind me?"))

            val input = "Let's meet on Tuesday, no wait, Wednesday at noon."
            val start = System.currentTimeMillis()
            val output = host.process(input)
            Log.i(TAG, "\"$input\" -> \"$output\" in ${System.currentTimeMillis() - start} ms")
            // The small model may fail (then the guard keeps the transcript), but never keeps the earlier version.
            if (output != null) assertFalse(output, "Tuesday" in output)
        } finally {
            host.close()
            scope.cancel()
            prefs.setLlmPostprocessEnabled(wasEnabled)
            if (!hadApp) prefs.setLlmPostprocessApp(TEST_PACKAGE, false)
        }
    }

    private companion object {
        const val TAG = "PostProcessorHostTest"
        const val TEST_PACKAGE = "org.example.notes"
    }
}
