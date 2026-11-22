package net.interstellarai.unreminder.di

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

class AppModuleClockTest {

    private val originalDefault = TimeZone.getDefault()

    @After
    fun restoreDefaultZone() {
        TimeZone.setDefault(originalDefault)
    }

    @Test
    fun `the provided clock follows a device time-zone change without being rebuilt`() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Madrid"))
        val clock = AppModule.provideClock()
        assertEquals(ZoneId.of("Europe/Madrid"), ZonedDateTime.now(clock).zone)

        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        assertEquals(ZoneId.of("America/New_York"), ZonedDateTime.now(clock).zone)
    }
}
