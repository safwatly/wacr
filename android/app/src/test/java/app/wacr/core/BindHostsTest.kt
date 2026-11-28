package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BindHostsTest {
    @Test fun acceptsLoopbackAndWildcard() {
        for (h in listOf("127.0.0.1", "0.0.0.0", "localhost", "LOCALHOST", "::1", "::", "192.168.1.8", "100.64.0.1")) {
            assertTrue(h, BindHosts.isAllowed(h))
        }
    }

    @Test fun refusesHostnamesAndJunk() {
        for (h in listOf("", " ", "example.com", "127.0.0.1.evil.com", "0.0.0.0;x", "1.2.3", "999.0.0.1", "http://127.0.0.1")) {
            assertFalse(h, BindHosts.isAllowed(h))
        }
        assertEquals("127.0.0.1", BindHosts.normalize("example.com"))
        assertEquals("127.0.0.1", BindHosts.normalize("  "))
        assertEquals("10.0.0.2", BindHosts.normalize(" 10.0.0.2 "))
    }
}
