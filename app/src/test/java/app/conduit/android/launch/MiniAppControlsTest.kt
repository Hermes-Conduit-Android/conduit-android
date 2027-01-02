package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import app.conduit.android.ConduitApp
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import app.conduit.android.voice.SpeechRecognizers
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowCameraManager
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppControlsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val recognizerIntent get() = Intent(RecognitionService.SERVICE_INTERFACE)
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val printed = mutableListOf<String>()
    private var printedOk = true
    private lateinit var realPrint: (Activity, WebView, String) -> Boolean

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        printed.clear()
        ShadowTextToSpeech.reset()
        // Robolectric keeps added intent handlers between tests: start with no speech service.
        shadowOf(context.packageManager).removeResolveInfosForIntent(recognizerIntent, RECOGNIZER)
        if (!::realPrint.isInitialized) realPrint = MiniAppPrint.start
        MiniAppPrint.start = { _, _, name -> printed += name; printedOk }
    }

    @After
    fun cleanUp() {
        if (::realPrint.isInitialized) MiniAppPrint.start = realPrint
        MiniAppSpeech.available = { SpeechRecognizers.hasOtherService(it) }
    }

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    private fun MiniAppActivity.page(message: String, from: String? = null, top: Boolean = true) =
        receive(saved, message, Uri.parse(from ?: MiniAppParse.origin(saved.id, saved.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun question(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    private fun answer(button: Int) {
        waitUntil { question() != null }
        val dialog = question()!!
        val buttonView = dialog.getButton(button)
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(buttonView.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        buttonView.performClick()
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun ok(reply: JSONObject) = assertTrue(reply.toString(), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun event(reply: JSONObject): JSONObject = reply.getJSONObject("event")

    private val keyguard: ShadowKeyguardManager get() = shadowOf(context.getSystemService(KeyguardManager::class.java))

    // ---- speaking text aloud

    @Test
    fun speakReadsTheTextAndSaysWhenItEnds() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"Hello there","rate":1.5}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.single().toString())
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Hello there", shadowOf(voice).lastSpokenText)
        shadowOf(voice).utteranceProgressListener.onDone("mini-app")
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"1","event":{"done":true}}""", replies.last().toString())

        // Stopping it silences what it was saying.
        activity.page("""{"id":"2","device":"speak","options":{"text":"Rather long"}}""")
        waitUntil { replies.size == 3 }
        val second = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(second).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        activity.page("""{"stop":"2"}""")
        waitUntil { shadowOf(second).isStopped || shadowOf(second).isShutdown }
    }

    @Test
    fun speakRefusesNothingToSayAndLongText() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"  "}}""")
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.first().toString())
        assertEquals("There's nothing to say", event(replies.last()).getString("error"))
        activity.page("""{"id":"2","device":"speak","options":{"text":"${"a".repeat(TextToSpeech.getMaxSpeechInputLength() + 1)}"}}""")
        waitUntil { replies.size == 4 }
        assertEquals("That's too long to say at once", event(replies.last()).getString("error"))
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun finishedSpeechIsNotSpokenAgainWhenTheAppComesBack() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""")
        waitUntil { replies.size == 1 }
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"1","event":{"done":true}}""", replies[1].toString())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(voice, ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun speechThatFinishesJustAsTheAppLeavesIsNotSpokenAgain() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""")
        waitUntil { replies.size == 1 }
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS)
        val listener = shadowOf(voice).utteranceProgressListener!!
        // The engine finishes on its own thread; the notice reaches the main thread only after the app has left.
        val engine = Thread { listener.onDone("mini-app") }
        engine.start()
        engine.join()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"1","event":{"done":true}}""", replies[1].toString())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(voice, ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun aPhoneWithoutASpeechEngineSaysSoAsAnEvent() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""")
        waitUntil { replies.size == 1 }
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(voice).onInitListener.onInit(TextToSpeech.ERROR)
        waitUntil { replies.size == 2 }
        assertEquals("This phone can't speak text", event(replies.last()).getString("error"))
    }

    @Test
    fun speakIsAskedForAndARefusalLeavesTheAppWorking() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""")
        waitUntil { question() != null }
        assertEquals("Read text aloud", shadowOf(question()!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("speak" to false), saved.permissions)
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun wrongOriginsGetNothingAndATakenBackSpeakStaysEnded() {
        val activity = runningApp()
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""", top = false)
        activity.page("""{"id":"1","device":"speak","options":{"text":"hello"}}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        activity.page("""{"id":"2","device":"speak","options":{"text":"hello"}}""")
        waitUntil { replies.size == 1 }
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS)
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"2","event":{"done":true}}""", replies[1].toString())
        // Taking the permission back afterwards leaves the finished call alone and silences nothing again.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SPEAK, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, replies.size)
        assertTrue(shadowOf(voice).isStopped || shadowOf(voice).isShutdown)
        // Allowed again, the next call gets a fresh engine.
        allow(MiniAppFeature.SPEAK)
        activity.page("""{"id":"3","device":"speak","options":{"text":"again"}}""")
        waitUntil { replies.size == 3 }
        assertNotSame(voice, ShadowTextToSpeech.getLastTextToSpeechInstance())
    }

    @Test
    fun aRemovedAppCantSpeakOrListen() {
        val activity = runningApp()
        val old = saved
        allow(MiniAppFeature.SPEAK, MiniAppFeature.LISTEN)
        assertTrue(MiniAppActivity.remove(context, saved))
        activity.receive(old, """{"id":"1","device":"speak","options":{"text":"hi"}}""", Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
    }

    // ---- speech to text

    private fun offerRecognizer() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        val service = ResolveInfo()
        service.serviceInfo = android.content.pm.ServiceInfo().apply { packageName = RECOGNIZER }
        shadowOf(context.packageManager).addResolveInfoForIntent(recognizerIntent, service)
    }

    private fun recognizerListener(): RecognitionListener {
        val recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        val state = ReflectionHelpers.callInstanceMethod<Any>(recognizer, "getState")
        return ReflectionHelpers.getField(state, "recognitionListener")
    }

    private fun results(vararg words: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(*words)) }

    @Test
    fun listenGivesPartialsSentencesAndErrorsUntilStopped() {
        offerRecognizer()
        val activity = runningApp()
        allow(MiniAppFeature.LISTEN)
        grantAndroid(Manifest.permission.RECORD_AUDIO)
        activity.page("""{"id":"1","device":"listen","options":{"language":"en-GB"}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.single().toString())
        val made = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        assertEquals("en-GB", shadowOf(made).lastRecognizerIntent.getStringExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE))
        val listener = recognizerListener()
        listener.onPartialResults(results("hel"))
        waitUntil { replies.size == 2 }
        assertEquals("hel", event(replies.last()).getString("partial"))
        listener.onResults(results("hello", "yellow"))
        waitUntil { replies.size == 3 }
        assertEquals("hello", event(replies.last()).getString("text"))
        assertFalse(shadowOf(made).isDestroyed)
        listener.onError(SpeechRecognizer.ERROR_NO_MATCH)
        waitUntil { replies.size == 4 }
        assertEquals("Didn't catch that", event(replies.last()).getString("error"))
        assertTrue(shadowOf(made).isDestroyed)
    }

    @Test
    fun aFailedListenIsNotRestartedWhenTheAppComesBack() {
        offerRecognizer()
        val activity = runningApp()
        allow(MiniAppFeature.LISTEN)
        grantAndroid(Manifest.permission.RECORD_AUDIO)
        activity.page("""{"id":"1","device":"listen"}""")
        waitUntil { replies.size == 1 }
        val made = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        recognizerListener().onError(SpeechRecognizer.ERROR_NO_MATCH)
        waitUntil { replies.size == 2 }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(made, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    @Test
    fun listenStopEndsTheMicrophoneAndAndroidAsksForIt() {
        offerRecognizer()
        val activity = runningApp()
        allow(MiniAppFeature.LISTEN)
        // Conduit doesn't hold the microphone yet: Android asks, and a no says why.
        activity.page("""{"id":"1","device":"listen"}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), request.requestedPermissions.toList())
        ReflectionHelpers.setField(Activity::class.java, activity, "mHasCurrentPermissionsRequest", false)
        activity.onRequestPermissionsResult(request.requestCode, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs microphone access for this. You can allow it in Settings.")

        grantAndroid(Manifest.permission.RECORD_AUDIO)
        replies.clear()
        activity.page("""{"id":"2","device":"listen"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val made = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        activity.page("""{"stop":"2"}""")
        waitUntil { shadowOf(made).isDestroyed }
    }

    @Test
    fun aPhoneWithNoMicrophoneOrSpeechServiceSaysWhatsMissing() {
        MiniAppSpeech.available = { false }
        val activity = runningApp()
        allow(MiniAppFeature.LISTEN)
        activity.page("""{"id":"1","device":"listen"}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no microphone")
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        replies.clear()
        activity.page("""{"id":"2","device":"listen"}""")
        for (i in 0 until 300) { shadowOf(Looper.getMainLooper()).idle(); if (replies.isNotEmpty()) break; Thread.sleep(10) }
        assertEquals("recognizer=" + SpeechRecognizer.isRecognitionAvailable(context) + " replies=" + replies, 1, replies.size)
        refused(replies.last(), "This phone can't turn speech into text")
        assertTrue(MiniAppFeature.LISTEN in MiniAppDevice.lacking(activity))
        offerRecognizer()
        MiniAppSpeech.available = { SpeechRecognizers.hasOtherService(it) }
        assertFalse(MiniAppFeature.LISTEN in MiniAppDevice.lacking(activity))
    }

    // ---- confirming it's you

    @Test
    fun confirmGivesYesOrNoFromThePhonesOwnScreenLock() {
        keyguard.setIsDeviceSecure(true)
        val activity = runningApp()
        allow(MiniAppFeature.CONFIRM)
        activity.page("""{"id":"1","device":"confirm"}""")
        var prompt: Intent? = null
        waitUntil { prompt = shadowOf(activity).nextStartedActivityForResult?.intent; prompt != null }
        assertEquals("Timer", prompt!!.getStringExtra("android.app.extra.TITLE"))
        shadowOf(activity).receiveResult(prompt!!, Activity.RESULT_OK, null)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":true}""", replies.single().toString())

        activity.page("""{"id":"2","device":"confirm"}""")
        var second: Intent? = null
        waitUntil { second = shadowOf(activity).nextStartedActivityForResult?.intent; second != null }
        shadowOf(activity).receiveResult(second!!, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"2","ok":true,"value":false}""", replies.last().toString())
    }

    @Test
    fun confirmNeedsAScreenLock() {
        keyguard.setIsDeviceSecure(false)
        val activity = runningApp()
        allow(MiniAppFeature.CONFIRM)
        activity.page("""{"id":"1","device":"confirm"}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Set a screen lock on this phone first")
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        assertTrue(MiniAppFeature.CONFIRM in MiniAppDevice.lacking(activity))
    }

    // ---- rotation, flashlight, volume, battery, links, printing, small window

    @Test
    fun rotateLocksTheScreenUntilStoppedOrTakenBack() {
        val activity = runningApp()
        allow(MiniAppFeature.ROTATE)
        activity.page("""{"id":"1","device":"rotate","options":{"mode":"landscape"}}""")
        waitUntil { replies.size == 1 }
        assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
        activity.page("""{"id":"2","device":"rotate","options":{"mode":"portrait"}}""")
        waitUntil { replies.size == 2 }
        assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
        // Taking it back stops what it started and frees the screen.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.ROTATE, false)
        waitUntil { activity.requestedOrientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        waitUntil { replies.size == 3 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        // Allowed again, a mode it can't do says so as an event and leaves the screen free.
        allow(MiniAppFeature.ROTATE)
        activity.page("""{"id":"3","device":"rotate","options":{"mode":"sideways"}}""")
        waitUntil { replies.size == 5 }
        assertEquals("Rotation can be portrait, landscape or auto", event(replies[4]).getString("error"))
        assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
    }

    @Test
    fun torchTurnsTheFlashlightOnAndOff() {
        val activity = runningApp()
        allow(MiniAppFeature.TORCH)
        activity.page("""{"id":"1","device":"torch"}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no flashlight")

        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_FLASH, true)
        val manager = context.getSystemService(CameraManager::class.java)
        val shadowManager = shadowOf(manager) as ShadowCameraManager
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(characteristics).set(CameraCharacteristics.FLASH_INFO_AVAILABLE, true)
        shadowManager.addCamera("0", characteristics)
        replies.clear()
        activity.page("""{"id":"2","device":"torch"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(shadowManager.getTorchMode("0"))
        activity.page("""{"stop":"2"}""")
        waitUntil { !shadowManager.getTorchMode("0") }
    }

    @Test
    fun volumeReadsAndSetsTheMediaVolume() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setStreamMaxVolume(10)
        audio.setStreamVolume(4)
        val manager = context.getSystemService(AudioManager::class.java)
        val activity = runningApp()
        allow(MiniAppFeature.VOLUME)
        activity.page("""{"id":"1","device":"volume","options":{"op":"get"}}""")
        waitUntil { replies.size == 1 }
        val read = replies.single().getJSONObject("value")
        assertEquals(10, read.getInt("steps"))
        assertEquals(4, read.getInt("step"))
        assertEquals(0.4, read.getDouble("level"), 0.001)
        activity.page("""{"id":"2","device":"volume","options":{"op":"set","level":0.7}}""")
        waitUntil { replies.size == 2 }
        assertEquals(7, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
        activity.page("""{"id":"3","device":"volume","options":{"op":"set","level":9}}""")
        waitUntil { replies.size == 3 }
        assertEquals(10, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
        activity.page("""{"id":"4","device":"volume","options":{"op":"set"}}""")
        waitUntil { replies.size == 4 }
        refused(replies.last(), "The volume level must be from 0 to 1")
    }

    @Test
    fun batteryGivesItsState() {
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 80)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            putExtra(BatteryManager.EXTRA_TEMPERATURE, 305)
            putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
            putExtra(BatteryManager.EXTRA_TECHNOLOGY, "Li-ion")
        }
        RuntimeEnvironment.getApplication().sendStickyBroadcast(battery)
        val activity = runningApp()
        allow(MiniAppFeature.BATTERY)
        activity.page("""{"id":"1","device":"battery"}""")
        waitUntil { replies.size == 1 }
        val value = replies.single().getJSONObject("value")
        assertEquals(0.8, value.getDouble("level"), 0.001)
        assertTrue(value.getBoolean("charging"))
        assertEquals("usb", value.getString("plugged"))
        assertEquals(30.5, value.getDouble("temperature"), 0.001)
        assertEquals("good", value.getString("health"))
        assertEquals("Li-ion", value.getString("technology"))
    }

    @Test
    fun openStartsLinksAndSettingsScreensAndRefusesTheRest() {
        val activity = runningApp()
        allow(MiniAppFeature.OPEN)
        activity.page("""{"id":"1","device":"open","options":{"uri":"https://example.com/a"}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":true}""", replies.single().toString())
        assertEquals(Intent.ACTION_VIEW, shadowOf(activity).nextStartedActivity.action)
        activity.page("""{"id":"2","device":"open","options":{"page":"wifi"}}""")
        waitUntil { replies.size == 2 }
        assertEquals(Settings.ACTION_WIFI_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        activity.page("""{"id":"3","device":"open","options":{"page":"notifications"}}""")
        waitUntil { replies.size == 3 }
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        activity.page("""{"id":"4","device":"open","options":{"uri":"javascript:alert(1)"}}""")
        waitUntil { replies.size == 4 }
        refused(replies.last(), "Only web links, phone numbers, email, texts and places can be opened")
        activity.page("""{"id":"5","device":"open","options":{"page":"nowhere"}}""")
        waitUntil { replies.size == 5 }
        refused(replies.last(), "Unknown Settings screen")
        activity.page("""{"id":"6","device":"open"}""")
        waitUntil { replies.size == 6 }
        refused(replies.last(), "Say what to open")
    }

    @Test
    fun printOpensAndroidsPrintDialogForThePage() {
        val activity = runningApp()
        allow(MiniAppFeature.PRINT)
        activity.page("""{"id":"1","device":"print","options":{"name":"Receipt"}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":true}""", replies.single().toString())
        assertEquals(listOf("Receipt"), printed)
        activity.page("""{"id":"2","device":"print"}""")
        waitUntil { replies.size == 2 }
        assertEquals(listOf("Receipt", "Timer"), printed)
        printedOk = false
        activity.page("""{"id":"3","device":"print"}""")
        waitUntil { replies.size == 3 }
        refused(replies.last(), "Couldn't print this page. Try again.")
    }

    @Test
    fun pipShowsTheAppInASmallWindowAndClosesItWhenTakenBack() {
        val activity = runningApp()
        allow(MiniAppFeature.PIP)
        activity.page("""{"id":"1","device":"pip","options":{"aspect":1.777}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":true}""", replies.single().toString())
        assertTrue(activity.isInPictureInPictureMode)
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.PIP, false)
        waitUntil { activity.isFinishing }
    }

    // ---- the Clock app's alarms and timers

    private fun offerClock() {
        val clock = ComponentName("com.example.clock", "com.example.clock.HandleApiCalls")
        val pm = shadowOf(context.packageManager)
        pm.addActivityIfNotPresent(clock)
        pm.addIntentFilterForActivity(clock, IntentFilter(AlarmClock.ACTION_SET_ALARM).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        pm.addIntentFilterForActivity(clock, IntentFilter(AlarmClock.ACTION_SET_TIMER).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    @Test
    fun alarmAndTimerOpenTheClockAppWithTheirTime() {
        offerClock()
        val activity = runningApp()
        allow(MiniAppFeature.ALARM)
        activity.page("""{"id":"1","device":"alarm","options":{"hour":7,"minute":30,"label":"Wake up","days":[3,2,2,6],"skipUi":true}}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":true}""", replies.single().toString())
        val alarm = shadowOf(activity).nextStartedActivity
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
        assertEquals(7, alarm.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(30, alarm.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertEquals("Wake up", alarm.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertEquals(arrayListOf(2, 3, 6), alarm.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))
        assertTrue(alarm.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        // A timer opens the same Clock app, without the editor only when asked.
        activity.page("""{"id":"2","device":"timer","options":{"seconds":600,"label":"Tea"}}""")
        waitUntil { replies.size == 2 }
        assertEquals("""{"id":"2","ok":true,"value":true}""", replies.last().toString())
        val timer = shadowOf(activity).nextStartedActivity
        assertEquals(AlarmClock.ACTION_SET_TIMER, timer.action)
        assertEquals(600, timer.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals("Tea", timer.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertFalse(timer.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
    }

    @Test
    fun badAlarmAndTimerTimesAreRefusedBeforeTheClockOpens() {
        offerClock()
        val activity = runningApp()
        allow(MiniAppFeature.ALARM)
        activity.page("""{"id":"1","device":"alarm","options":{"hour":24,"minute":0}}""")
        waitUntil { replies.size == 1 }
        refused(replies.last(), "Say the alarm's hour (0 to 23) and minute")
        activity.page("""{"id":"2","device":"alarm","options":{"hour":7,"minute":0,"days":[0,8]}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "Days are numbers from 1 (Sunday) to 7 (Saturday)")
        activity.page("""{"id":"3","device":"timer","options":{"seconds":0}}""")
        waitUntil { replies.size == 3 }
        refused(replies.last(), "A timer can be from 1 second to 24 hours")
        activity.page("""{"id":"4","device":"timer","options":{"seconds":86401}}""")
        waitUntil { replies.size == 4 }
        refused(replies.last(), "A timer can be from 1 second to 24 hours")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aPhoneWithoutAClockAppSaysSo() {
        val activity = runningApp()
        allow(MiniAppFeature.ALARM)
        activity.page("""{"id":"1","device":"alarm","options":{"hour":7,"minute":30}}""")
        waitUntil { replies.size == 1 }
        refused(replies.last(), "This phone has no Clock app to set an alarm in")
        activity.page("""{"id":"2","device":"timer","options":{"seconds":60}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This phone has no Clock app to set a timer in")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun alarmIsAskedForAndARefusalLeavesTheAppWorking() {
        offerClock()
        val activity = runningApp()
        activity.page("""{"id":"1","device":"alarm","options":{"hour":7,"minute":30}}""")
        waitUntil { question() != null }
        assertEquals("Set alarms and timers in the Clock app", shadowOf(question()!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("alarm" to false), saved.permissions)
        assertNull(shadowOf(activity).nextStartedActivity)
        // A no is remembered, for timers too.
        activity.page("""{"id":"2","device":"timer","options":{"seconds":60}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertNull(question())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun theClockIsNeverReachedByAnotherOriginOrARemovedApp() {
        offerClock()
        val activity = runningApp()
        allow(MiniAppFeature.ALARM)
        activity.page("""{"id":"1","device":"alarm","options":{"hour":7,"minute":30}}""", top = false)
        activity.page("""{"id":"2","device":"alarm","options":{"hour":7,"minute":30}}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        val old = saved
        assertTrue(MiniAppActivity.remove(context, saved))
        activity.receive(old, """{"id":"3","device":"alarm","options":{"hour":7,"minute":30}}""", Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    // ---- full screen for a video or other view

    @Test
    fun fullscreenNeedsATapAndBackLeavesIt() {
        val activity = runningApp()
        val chrome = shadowOf(webView(activity.window.decorView)!!).webChromeClient
        var hidden = 0
        val callback = object : android.webkit.WebChromeClient.CustomViewCallback {
            override fun onCustomViewHidden() {
                hidden++
            }
        }
        val video = View(activity)
        // Without a tap on the page nothing goes full screen, and the page is told so.
        chrome.onShowCustomView(video, callback)
        assertEquals(1, hidden)
        assertNull(video.parent)
        // A tapped video fills the screen, hiding the page until it ends; Back leaves it.
        val tap = MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, 10f, 10f, 0)
        activity.dispatchTouchEvent(tap)
        chrome.onShowCustomView(video, callback)
        assertTrue(video.parent is ViewGroup)
        assertEquals(View.INVISIBLE, webView(activity.window.decorView)!!.visibility)
        // System Back leaves full screen and keeps the app open.
        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(2, hidden)
        assertNull(video.parent)
        assertEquals(View.VISIBLE, webView(activity.window.decorView)!!.visibility)
        assertFalse(activity.isFinishing)
        // With nothing full screen, Back closes the app as usual.
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    private companion object {
        const val RECOGNIZER = "test.recognizer"
    }

    private fun webView(view: View): WebView? = when {
        view is WebView -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { webView(view.getChildAt(it)) }
        else -> null
    }
}
