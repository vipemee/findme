package io.github.vipemee.hopmap.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A1-10: no account name, e-mail or URL credential reaches the diagnostic log. */
class LogRedactTest {

    @Test
    fun `account names in WebDAV URLs are replaced`() {
        assertEquals(
            "PUT https://murena.io/remote.php/dav/files/<user>/HopMap/solo/x/pos.bin -> 201",
            LogFile.redact("PUT https://murena.io/remote.php/dav/files/john.doe/HopMap/solo/x/pos.bin -> 201"),
        )
        assertEquals("GET https://h/remote.php/webdav/files/<user>", LogFile.redact("GET https://h/remote.php/webdav/files/alice"))
        assertEquals("x /dav/uploads/<user>/123", LogFile.redact("x /dav/uploads/bob@x.org/123"))
    }

    @Test
    fun `e-mails and URL credentials are replaced`() {
        assertEquals("share to <email> failed", LogFile.redact("share to jane.doe@murena.io failed"))
        val r = LogFile.redact("GET https://alice:s3cret@host/path")
        assertFalse(r.contains("s3cret"))
        assertEquals("GET https://<creds>@host/path", r)
    }

    @Test
    fun `ordinary lines are untouched`() {
        val line = "cycle OK (group 47fc868b…, 3 known position(s))"
        assertEquals(line, LogFile.redact(line))
    }
}
