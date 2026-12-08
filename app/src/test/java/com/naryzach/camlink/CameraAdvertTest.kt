package com.naryzach.camlink

import com.naryzach.camlink.canon.CameraAdvert
import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.link.whenAwake
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

@OptIn(ExperimentalCoroutinesApi::class)
class CameraAdvertTest {
    @Test
    fun `reads the advertisement the R6 II sent in pairing mode`() {
        // captured from the phone's pairing record: model 0x330B, no phone registered yet, switched on
        val advert = CameraAdvert.parse(bytes(0x01, 0x0B, 0x33, 0x00, 0x00, 0x02))!!
        assertEquals(CameraPower.On, advert.power)
        assertEquals(0x330B, advert.modelId)
    }

    @Test
    fun `the status bits give asleep, awake and switched off, whatever the other bit says`() {
        fun power(status: Int) = CameraAdvert.parse(bytes(0x01, 0x0B, 0x33, 0x12, 0x34, status))?.power
        assertEquals(CameraPower.AutoPowerOff, power(0x00))
        assertEquals(CameraPower.AutoPowerOff, power(0x01))
        assertEquals(CameraPower.On, power(0x02))
        assertEquals(CameraPower.On, power(0x03))
        assertEquals(CameraPower.SwitchedOff, power(0x04))
        assertNull(power(0x06))
    }

    @Test
    fun `reads the three states as the R6 II really sends them`() {
        fun power(status: Int) = CameraAdvert.parse(bytes(0x01, 0x0B, 0x33, 0x17, 0x49, status))?.power
        assertEquals(CameraPower.On, power(0x02))
        assertEquals(CameraPower.AutoPowerOff, power(0x01))
        assertEquals(CameraPower.SwitchedOff, power(0x05))
    }

    @Test
    fun `the long form carries no status and counts as awake`() {
        val long = ByteArray(19).also { it[0] = 1; it[1] = 0x0B; it[2] = 0x33 }
        assertEquals(CameraPower.On, CameraAdvert.parse(long)!!.power)
    }

    @Test
    fun `other data is not a camera`() {
        assertNull(CameraAdvert.parse(null))
        assertNull(CameraAdvert.parse(bytes()))
        assertNull(CameraAdvert.parse(bytes(0x02, 0x0B, 0x33, 0, 0, 2)))
        assertNull(CameraAdvert.parse(bytes(0x01, 0x0B, 0x33, 0, 0)))
    }

    private class Gate(scope: TestScope, settleMs: Long) {
        val said = MutableSharedFlow<CameraPower>(extraBufferCapacity = 16)
        var connect = false
        val job = scope.backgroundScope.launch {
            said.whenAwake(settleMs).first()
            connect = true
        }

        init {
            scope.runCurrent()
        }
    }

    private fun TestScope.says(gate: Gate, power: CameraPower) {
        gate.said.tryEmit(power)
        runCurrent()
    }

    @Test
    fun `with nothing to settle, an awake camera is connected to at once`() = runTest {
        val gate = Gate(this, settleMs = 0)
        says(gate, CameraPower.On)
        assertEquals(true, gate.connect)
    }

    @Test
    fun `a sleeping or switched off camera is never connected to`() = runTest {
        val gate = Gate(this, settleMs = 0)
        says(gate, CameraPower.AutoPowerOff)
        says(gate, CameraPower.SwitchedOff)
        advanceTimeBy(3_600_000)
        runCurrent()
        assertEquals(false, gate.connect)
    }

    @Test
    fun `awake just after a hang-up that turns into asleep is ignored`() = runTest {
        val gate = Gate(this, settleMs = 8_000)
        says(gate, CameraPower.On)
        advanceTimeBy(3_000)
        says(gate, CameraPower.AutoPowerOff)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(false, gate.connect)
    }

    @Test
    fun `waking after being asleep is acted on at once`() = runTest {
        val gate = Gate(this, settleMs = 8_000)
        says(gate, CameraPower.AutoPowerOff)
        advanceTimeBy(60_000)
        says(gate, CameraPower.On)
        assertEquals(true, gate.connect)
    }

    @Test
    fun `a camera that stays awake after a hang-up is reconnected once it has settled`() = runTest {
        val gate = Gate(this, settleMs = 8_000)
        says(gate, CameraPower.On)
        advanceTimeBy(5_000)
        says(gate, CameraPower.On) // repeated advertisements must not start the wait again
        assertEquals(false, gate.connect)
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(true, gate.connect)
    }
}
