package app.conduit.android.assistant

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ResolveInfoFlags
import android.speech.RecognitionService
import android.service.voice.VoiceInteractionService
import app.conduit.android.MainActivity
import app.conduit.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantManifestTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun parseXml(resId: Int): Pair<String, (String) -> String?> {
        val parser = app.resources.getXml(resId)
        var rootName = ""
        val values = mutableMapOf<String, String>()
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                rootName = parser.name
                for (i in 0 until parser.attributeCount) {
                    val value = parser.getAttributeValue(i)
                    if (value != null) values[parser.getAttributeName(i)] = value
                }
                break
            }
            parser.next()
        }
        return rootName to { name -> values[name] ?: values["android:$name"] }
    }

    private fun serviceInfo(name: String) =
        app.packageManager.getServiceInfo(ComponentName(app.packageName, name), PackageManager.GET_META_DATA)

    private fun hasService(intent: Intent, name: String): Boolean =
        app.packageManager.queryIntentServices(intent.setPackage(app.packageName), ResolveInfoFlags.of(0))
            .any { it.serviceInfo?.name == name }

    private fun resolveActivity(action: String): ActivityInfo? = app.packageManager
        .resolveActivity(Intent(action).setPackage(app.packageName), PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.takeIf { it.name == AssistantActivity::class.java.name }

    @Test
    fun `voice interaction service is permission gated and points at valid metadata`() {
        assertTrue(hasService(Intent(VoiceInteractionService.SERVICE_INTERFACE), ConduitVoiceInteractionService::class.java.name))
        val info = serviceInfo(ConduitVoiceInteractionService::class.java.name)
        assertTrue(info.exported)
        assertEquals("android.permission.BIND_VOICE_INTERACTION", info.permission)
        assertEquals(R.xml.voice_interaction_service, info.metaData.getInt("android.voice_interaction"))
        assertEquals(app.packageName, info.processName)

        val (root, attr) = parseXml(R.xml.voice_interaction_service)
        assertEquals("voice-interaction-service", root)
        val sessionService = attr("sessionService")
        val recognitionService = attr("recognitionService")
        assertEquals(ConduitVoiceInteractionSessionService::class.java.name, sessionService)
        assertEquals(ConduitRecognitionService::class.java.name, recognitionService)
        assertEquals(MainActivity::class.java.name, attr("settingsActivity"))
        assertEquals("true", attr("supportsAssist"))
        assertEquals("true", attr("supportsLaunchVoiceAssistFromKeyguard"))
        assertEquals("false", attr("supportsLocalInteraction"))
        assertFalse(sessionService!!.contains(".debug."))
        assertFalse(recognitionService!!.contains(".debug."))
        assertNotNull(Class.forName(sessionService))
        assertNotNull(Class.forName(recognitionService))
    }

    @Test
    fun `session service and recognition proxy are registered in the single app process`() {
        val session = serviceInfo(ConduitVoiceInteractionSessionService::class.java.name)
        assertTrue(session.exported)
        assertEquals("android.permission.BIND_VOICE_INTERACTION", session.permission)
        assertEquals(app.packageName, session.processName)

        val recognitionIntent = Intent(RecognitionService.SERVICE_INTERFACE).addCategory(Intent.CATEGORY_DEFAULT)
        assertTrue(hasService(recognitionIntent, ConduitRecognitionService::class.java.name))
        val recognition = serviceInfo(ConduitRecognitionService::class.java.name)
        assertTrue(recognition.exported)
        assertNull(recognition.permission)
        assertEquals(R.xml.recognition_service, recognition.metaData.getInt(RecognitionService.SERVICE_META_DATA))
        assertEquals(app.packageName, recognition.processName)

        val (root, attr) = parseXml(R.xml.recognition_service)
        assertEquals("recognition-service", root)
        assertEquals(MainActivity::class.java.name, attr("settingsActivity"))
    }

    @Test
    fun `assistant activity is translucent exported and excluded from recents`() {
        val resolved = resolveActivity(Intent.ACTION_ASSIST)
        assertNotNull("AssistantActivity must handle ACTION_ASSIST", resolved)
        assertTrue(resolved!!.exported)
        assertEquals(R.style.Theme_Conduit_AssistantOverlay, resolved.theme)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, resolved.launchMode)
        assertTrue(resolved.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertTrue(resolved.flags and ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS != 0)
        assertNotNull(resolveActivity(Intent.ACTION_VOICE_COMMAND))
    }
}
