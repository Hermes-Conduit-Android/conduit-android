package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoPickerLimitTest {
    @Test fun takesTheSystemMaximumOnAndroid13AndLater() {
        assertEquals(150, photoPickerMaximum(sdkInt = 34) { 150 })
        assertEquals(100, photoPickerMaximum(sdkInt = 33) { 100 })
    }

    @Test fun olderPickersTakeAHundred() {
        assertEquals(100, photoPickerMaximum(sdkInt = 32) { error("not asked below Android 13") })
        assertEquals(100, photoPickerMaximum(sdkInt = 26) { error("not asked below Android 13") })
    }
}
