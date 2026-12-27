package app.rille.dj.audio

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CueRingTest {
    @Test fun `fifo ordering survives wrap around`() {
        val ring = AudioStream.CueRing(capacity = 3, chunkSize = 2)
        val running = AtomicBoolean(true)
        val active = AtomicBoolean(true)
        val out = FloatArray(2)

        ring.offer(floatArrayOf(1f, 2f))
        ring.offer(floatArrayOf(3f, 4f))
        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(1f, 2f), out, 0f)

        ring.offer(floatArrayOf(5f, 6f))
        ring.offer(floatArrayOf(7f, 8f))
        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(3f, 4f), out, 0f)
        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(5f, 6f), out, 0f)
        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(7f, 8f), out, 0f)
    }

    @Test fun `overflow drops oldest chunk without blocking`() {
        val ring = AudioStream.CueRing(capacity = 2, chunkSize = 2)
        val running = AtomicBoolean(true)
        val active = AtomicBoolean(true)
        val out = FloatArray(2)

        ring.offer(floatArrayOf(1f, 1f))
        ring.offer(floatArrayOf(2f, 2f))
        ring.offer(floatArrayOf(3f, 3f))

        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(2f, 2f), out, 0f)
        assertTrue(ring.poll(out, running, active))
        assertArrayEquals(floatArrayOf(3f, 3f), out, 0f)
    }

    @Test fun `poll exits cleanly when stopped and woken`() {
        val ring = AudioStream.CueRing(capacity = 2, chunkSize = 2)
        val running = AtomicBoolean(true)
        val active = AtomicBoolean(true)
        val out = FloatArray(2)
        var result = true
        val waiter = Thread { result = ring.poll(out, running, active) }
        waiter.start()
        Thread.sleep(30)
        active.set(false)
        ring.wakeAll()
        waiter.join(500)
        assertFalse(waiter.isAlive)
        assertFalse(result)
    }
}
