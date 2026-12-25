package com.xnotes.platform.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebDavAddressTest {
    @Test fun anAddressNeedsNoScheme() {
        assertEquals("https://nas.example.ts.net/webdav", WebDavCloud.address(" nas.example.ts.net/webdav ").toString())
        assertEquals("https://nas.example.ts.net:8443/dav/", WebDavCloud.address("https://nas.example.ts.net:8443/dav/").toString())
    }

    @Test fun plainHttpAndNonsenseAreRefused() {
        assertNull(WebDavCloud.address("http://nas.example.ts.net/webdav"))
        assertNull(WebDavCloud.address("http://127.0.0.1.example.com/webdav"))
        assertNull(WebDavCloud.address(""))
        assertNull(WebDavCloud.address("not an address"))
    }
}
