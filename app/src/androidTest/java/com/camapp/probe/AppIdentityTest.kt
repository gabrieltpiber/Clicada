package com.camapp.probe

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/** The app was renamed from CamApp to clicada, which must not cost anyone their photos. */
class AppIdentityTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun isCalledClicada() {
        assertEquals("clicada.", app.applicationInfo.loadLabel(app.packageManager).toString())
    }

    /** Android would install another ID as a separate app, and the originals would stay behind in the old one. */
    @Test fun stillUpdatesTheAppFromBeforeTheRename() {
        assertEquals("com.camapp.probe", app.packageName)
    }
}
