package live.koharu.pcremote

import org.junit.Assert.assertEquals
import org.junit.Test

/** v7.1.1: fs.write step cards must surface the exact path returned by the PC server. */
class WriteSummaryTest {
    @Test
    fun usesServerMessageWithExactPath() {
        val msg = "저장 완료: C:\\Users\\koharu\\Desktop\\hello.txt (15 bytes)"
        assertEquals(msg, fmtWriteSummary("C:\\Users\\koharu\\Desktop\\hello.txt", 15, msg))
    }

    @Test
    fun fallsBackToPathWhenMessageMissing() {
        assertEquals(
            "C:\\Users\\koharu\\Desktop\\hello.txt · 15 bytes 저장",
            fmtWriteSummary("C:\\Users\\koharu\\Desktop\\hello.txt", 15, ""),
        )
    }

    @Test
    fun fallsBackToBytesOnlyWhenPathMissing() {
        assertEquals("15 bytes 저장", fmtWriteSummary("", 15, "  "))
    }
}
