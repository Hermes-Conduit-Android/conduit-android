package app.conduit.android.assistant

import android.app.Application
import android.content.AttributionSource
import android.os.Bundle
import android.speech.RecognitionService
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ConduitRecognitionServiceTest {
    private fun recordingCallback(service: RecognitionService, events: MutableList<String>): RecognitionService.Callback {
        val listenerClass = Class.forName("android.speech.IRecognitionListener")
        val remote = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) { _, method, args ->
            when (method.name) {
                "onSegmentResults" -> events += "segment:${(args?.firstOrNull() as? Bundle)?.getString("seg")}"
                "onEndOfSegmentedSession" -> events += "endSegmented"
                "onResults" -> events += "results:${(args?.firstOrNull() as? Bundle)?.getString("res")}"
                else -> Unit
            }
            null
        }
        val ctor = RecognitionService.Callback::class.java.getDeclaredConstructor(
            RecognitionService::class.java,
            listenerClass,
            AttributionSource::class.java,
        )
        ctor.isAccessible = true
        return ctor.newInstance(service, remote, null)
    }

    @Test
    fun `forwards segmented and final results only while callback is active`() {
        val service = Robolectric.setupService(ConduitRecognitionService::class.java)
        val events = mutableListOf<String>()
        val callback = recordingCallback(service, events)
        val listener = service.createForwardingListener(callback)
        service.setActiveCallbackForTest(callback)

        val segment = Bundle().apply { putString("seg", "hello") }
        val finalBundle = Bundle().apply { putString("res", "hello world") }

        listener.onSegmentResults(segment)
        listener.onEndOfSegmentedSession()
        listener.onResults(finalBundle)

        assertEquals(listOf("segment:hello", "endSegmented", "results:hello world"), events)

        // Once replaced or released, stale listener callbacks must not forward.
        service.setActiveCallbackForTest(null)
        listener.onSegmentResults(segment)
        listener.onEndOfSegmentedSession()
        listener.onResults(finalBundle)

        assertEquals(listOf("segment:hello", "endSegmented", "results:hello world"), events)
    }
}
