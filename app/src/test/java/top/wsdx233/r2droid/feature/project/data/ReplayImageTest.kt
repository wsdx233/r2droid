package top.wsdx233.r2droid.feature.project.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReplayImageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `native jump records preserve directed unsigned addresses and reject invalid edges`() {
        val image = ReplayImage()
        val high = Long.MIN_VALUE + 0x1000
        assertFalse(image.addJump(-1L, 0x20))
        assertFalse(image.addJump(high, -1L))
        assertFalse(image.addJump(high, high))
        assertTrue(image.addJump(high, 0x20))
        assertFalse(image.empty)
        assertTrue(image.addJump(0x40, high))

        val file = temp.newFile("jumps.rprj")
        image.write(file)
        val expected = ByteBuffer.allocate(85).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x4a525052).putInt(6) // Header
            putInt(68).putInt(11).putInt(2) // Xrefs
            putInt(-1).putLong(high).putInt(-1).putLong(0x20).putInt(0x6a)
            putInt(-1).putLong(0x40).putInt(-1).putLong(high).putInt(0x6a)
            putInt(9).putInt(7).put(0) // Empty string table
        }
        assertArrayEquals(expected.array(), file.readBytes())
    }
}
