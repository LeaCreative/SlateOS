package slate.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone half of settings sync must agree with the watch half exactly.
 *
 * Golden vectors match `slate::settings_sync::encode` (wire version 7).
 */
class WatchSettingsTest {
    @Test
    fun encodeMatchesFirmwareGoldenDefaults() {
        val bytes = WatchSettings.encode(
            WatchSettings.Payload(
                revision = 0L,
                tiltEnabled = true,
                wakeSeconds = 20,
                showSteps = true,
                showDiag = true,
                hrEnabled = false,
            ),
        )
        assertContentEquals(
            byteArrayOf(
                0x21, 0x07, 0x00, 0x00, 0x00, 0x00, 0x01, 0x14, 0x01, 0x01, 0x00,
                0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                0x10, 0x84.toByte(),
                0x01, // raise Normal
                0x00, // shake Off
                0x01, // shake Normal
                0x01, // haptic On
                0x00, // calendar popup Off
                0x00, // notif fullscreen Off
                0x02, // heartbeat 2s
            ),
            bytes,
        )
    }

    @Test
    fun encodeMatchesFirmwareGoldenEverythingOff() {
        val bytes = WatchSettings.encode(
            WatchSettings.Payload(
                revision = 1L,
                tiltEnabled = false,
                wakeSeconds = 0,
                showSteps = false,
                showDiag = false,
                hrEnabled = false,
                raiseSensitivity = WatchSettings.SENS_SOFT,
                shakeEnabled = true,
                shakeSensitivity = WatchSettings.SENS_HARD,
                hapticEnabled = false,
                calendarPopup = true,
                notifFullscreen = true,
                heartbeatPeriodS = 4,
            ),
        )
        assertContentEquals(
            byteArrayOf(
                0x21, 0x07, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                0x10, 0x84.toByte(),
                0x00, 0x01, 0x02,
                0x00, // haptic Off
                0x01, // calendar popup On
                0x01, // notif fullscreen On
                0x04, // heartbeat 4s
            ),
            bytes,
        )
    }

    @Test
    fun encodeMatchesFirmwareGoldenMixed() {
        val bytes = WatchSettings.encode(
            WatchSettings.Payload(
                revision = 7L,
                tiltEnabled = true,
                wakeSeconds = 120,
                showSteps = false,
                showDiag = false,
                hrEnabled = true,
                uiChrome = 0x07E0,
                faceBright = 0xF800,
                faceDim = 0x001F,
                raiseSensitivity = WatchSettings.SENS_HARD,
                shakeEnabled = true,
                shakeSensitivity = WatchSettings.SENS_SOFT,
            ),
        )
        assertContentEquals(
            byteArrayOf(
                0x21, 0x07, 0x07, 0x00, 0x00, 0x00, 0x01, 0x78, 0x00, 0x00, 0x01,
                0xE0.toByte(), 0x07,
                0x00, 0xF8.toByte(),
                0x1F, 0x00,
                0x02, 0x01, 0x00,
                0x01, // haptic On (default)
                0x00, 0x00,
                0x02, // heartbeat 2s
            ),
            bytes,
        )
    }

    @Test
    fun encodeMatchesFirmwareGoldenHighRevision() {
        val bytes = WatchSettings.encode(
            WatchSettings.Payload(
                revision = 0xDEADBEEFL,
                tiltEnabled = false,
                wakeSeconds = 60,
                showSteps = true,
                showDiag = false,
                hrEnabled = true,
            ),
        )
        assertContentEquals(
            byteArrayOf(
                0x21, 0x07, 0xEF.toByte(), 0xBE.toByte(), 0xAD.toByte(), 0xDE.toByte(),
                0x00, 0x3C, 0x01, 0x00, 0x01,
                0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                0x10, 0x84.toByte(),
                0x01, 0x00, 0x01,
                0x01, // haptic On (default)
                0x00, 0x00,
                0x02,
            ),
            bytes,
        )
    }

    @Test
    fun decodesWhatTheFirmwareEncodes() {
        val fromWatch = byteArrayOf(
            0x21, 0x07, 0xEF.toByte(), 0xBE.toByte(), 0xAD.toByte(), 0xDE.toByte(),
            0x00, 0x3C, 0x01, 0x00, 0x01,
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0x10, 0x84.toByte(),
            0x02, 0x01, 0x00,
            0x00, // haptic Off
            0x01, // calendar popup On
            0x00, // notif fullscreen Off
            0x04, // heartbeat 4s
        )
        val p = WatchSettings.decode(fromWatch)
        assertNotNull(p)
        assertEquals(0xDEADBEEFL, p.revision)
        assertFalse(p.tiltEnabled)
        assertEquals(60, p.wakeSeconds)
        assertTrue(p.showSteps)
        assertFalse(p.showDiag)
        assertTrue(p.hrEnabled)
        assertEquals(0xFFFF, p.uiChrome)
        assertEquals(0xFFFF, p.faceBright)
        assertEquals(0x8410, p.faceDim)
        assertEquals(WatchSettings.SENS_HARD, p.raiseSensitivity)
        assertTrue(p.shakeEnabled)
        assertEquals(WatchSettings.SENS_SOFT, p.shakeSensitivity)
        assertFalse(p.hapticEnabled)
        assertTrue(p.calendarPopup)
        assertFalse(p.notifFullscreen)
        assertEquals(4, p.heartbeatPeriodS)
    }

    @Test
    fun decodeRejectsShortBuffer() {
        assertNull(WatchSettings.decode(ByteArray(10)))
    }

    @Test
    fun decodeRejectsWrongOpcode() {
        val bytes = WatchSettings.encode(WatchSettings.Payload())
        bytes[0] = 0x10
        assertNull(WatchSettings.decode(bytes))
    }

    @Test
    fun decodeRejectsFutureWireVersion() {
        val bytes = WatchSettings.encode(WatchSettings.Payload())
        bytes[1] = (WatchSettings.WIRE_VERSION + 1).toByte()
        assertNull(WatchSettings.decode(bytes))
    }

    @Test
    fun differsIgnoresRevision() {
        val a = WatchSettings.Payload(revision = 1L, hrEnabled = true)
        val b = WatchSettings.Payload(revision = 99L, hrEnabled = true)
        assertFalse(WatchSettings.differs(a, b))
        assertTrue(WatchSettings.differs(a, b.copy(hrEnabled = false)))
        assertTrue(WatchSettings.differs(a, b.copy(uiChrome = 0x07E0)))
        assertTrue(WatchSettings.differs(a, b.copy(shakeEnabled = true)))
        assertTrue(WatchSettings.differs(a, b.copy(hapticEnabled = false)))
        assertTrue(WatchSettings.differs(a, b.copy(calendarPopup = true)))
        assertTrue(WatchSettings.differs(a, b.copy(notifFullscreen = true)))
        assertTrue(WatchSettings.differs(a, b.copy(heartbeatPeriodS = 4)))
    }

    @Test
    fun conflictWatchWins() {
        val watch = WatchSettings.Payload(revision = 9L, tiltEnabled = true)
        val phone = WatchSettings.Payload(revision = 9L, tiltEnabled = false)
        assertFalse(WatchSettings.shouldApply(watch, phone, selfIsWatch = true))
        assertTrue(WatchSettings.shouldApply(phone, watch, selfIsWatch = false))
    }

    @Test
    fun nextRevisionIsLamport() {
        assertEquals(6L, WatchSettings.nextRevision(5L, 5L))
        assertEquals(7L, WatchSettings.nextRevision(5L, 6L))
        assertEquals(0xFFFFFFFFL, WatchSettings.nextRevision(0xFFFFFFFFL, 0L))
    }

    @Test
    fun clampSensUnknownToNormal() {
        assertEquals(WatchSettings.SENS_NORMAL, WatchSettings.clampSens(9))
        assertEquals(WatchSettings.SENS_SOFT, WatchSettings.clampSens(0))
    }

    @Test
    fun clampHeartbeatOnlyTwoOrFour() {
        assertEquals(2, WatchSettings.clampHeartbeatPeriodS(2))
        assertEquals(4, WatchSettings.clampHeartbeatPeriodS(4))
        assertEquals(2, WatchSettings.clampHeartbeatPeriodS(3))
        assertEquals(2, WatchSettings.clampHeartbeatPeriodS(0))
    }
}
