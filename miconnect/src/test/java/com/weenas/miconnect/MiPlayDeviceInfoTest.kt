package com.weenas.miconnect

import org.junit.Assert.assertEquals
import org.junit.Test

class MiPlayDeviceInfoTest {
    @Test
    fun advertisesScreenSoundDeviceTypeWithAudioOnlyCapabilities() {
        val fields = MiPlayDeviceInfo.fields("Living Room TV", "test-device-id")

        assertEquals("Living Room TV", fields["name"])
        assertEquals("test-device-id", fields["deviceId"])
        assertEquals("16", fields["deviceType"])
        assertEquals("audio", fields["support"])
        assertEquals("0", fields["videoFlowCapacity"])
        assertEquals("1", fields["canRevCtrl"])
        assertEquals("1", fields["needAblum"])
        assertEquals("1", fields["needLrc"])
        assertEquals("1", fields["needPos"])
    }
}
