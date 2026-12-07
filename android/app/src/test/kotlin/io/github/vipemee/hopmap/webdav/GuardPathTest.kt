package io.github.vipemee.hopmap.webdav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A1-9: HopMap only ever touches its own WebDAV folders, by exact path segments. */
class GuardPathTest {

    private val gid = "0123456789abcdef0123456789abcdef"

    @Test
    fun allowsHopMapTreeAndGroupMounts() {
        for (p in listOf(
            "/remote.php/webdav/",
            "/remote.php/webdav",
            "/remote.php/dav/files/alice/",
            "/remote.php/webdav/HopMap",
            "/remote.php/webdav/HopMap/solo/abc/hist/2026-12-07.bin",
            "/remote.php/dav/files/alice@murena.io/HopMap/pairing/x.json",
            "/remote.php/webdav/$gid/pos/m.bin",
            "/remote.php/webdav/Shared/$gid/mls/",
            "/remote.php/webdav/$gid (2)/config.bin",
            "/nextcloud/remote.php/webdav/HopMap/",
            "/public.php/webdav/pos/x.bin",
        )) assertTrue(p, WebDavClient.isAllowedDavPath(p))
    }

    @Test
    fun refusesEverythingElse() {
        for (p in listOf(
            "",
            "/remote.php/webdav/HopMapX/a",
            "/remote.php/webdav/Documents/secret.pdf",
            "/remote.php/webdav/HopMap/../Documents/secret.pdf",
            "/remote.php/webdav/HopMap/./x",
            "/remote.php/webdav//Documents",
            "/remote.php/webdav/Documents/HopMap-notes.txt",
            "/remote.php/webdav/Documents/remote.php/webdav/Photos/x.jpg",
            "/remote.php/webdav/remote.php/webdav/HopMap/../../x",
            "/index.php/apps/files",
            "/remote.php/webdav/${gid}x/a",
        )) assertFalse(p, WebDavClient.isAllowedDavPath(p))
    }
}
