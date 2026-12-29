package com.custom.astrion.epson

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Epson Digest authentication: challenge parsing and a fixed blank-password vector. */
class EpsonDigestTest {
    @Test
    fun `challenge parsing is order and quoting tolerant`() {
        val c = EpsonDigest.parseChallenge("""Digest realm="EpsonProjector", qop="auth", nonce="abc123", algorithm=MD5, opaque="op1"""")!!
        assertEquals("EpsonProjector", c.realm)
        assertEquals("abc123", c.nonce)
        assertEquals("auth", c.qop)
        assertEquals("MD5", c.algorithm)
        assertEquals("op1", c.opaque)

        // Unquoted values, no qop, no algorithm: qop stays null, algorithm defaults to MD5.
        val bare = EpsonDigest.parseChallenge("""Digest nonce=n1, realm=Realm""")!!
        assertEquals("Realm", bare.realm)
        assertNull(bare.qop)
        assertEquals("MD5", bare.algorithm)
        assertNull(bare.opaque)
    }

    @Test
    fun `several qop values are answered with auth`() {
        val c = EpsonDigest.parseChallenge("""Digest realm="r", nonce="n", qop="auth-int,auth"""")!!
        assertEquals("auth", c.qop)
        assertEquals("auth-int", EpsonDigest.parseChallenge("""Digest realm="r", nonce="n", qop="auth-int"""")!!.qop)
    }

    @Test
    fun `challenge parsing rejects what it cannot use`() {
        assertNull(EpsonDigest.parseChallenge("""Digest nonce=n1"""))
        assertNull(EpsonDigest.parseChallenge("""Digest realm=R"""))
        assertNull(EpsonDigest.parseChallenge("""Basic dXNlcjpwYXNz"""))
        assertNull(EpsonDigest.parseChallenge("""Digest realm=R, nonce=n1, algorithm=SHA-256"""))
        assertNull(EpsonDigest.parseChallenge(null))
        assertNull(EpsonDigest.parseChallenge(""))
    }

    @Test
    fun `fixed blank-password vector`() {
        // HA1 = MD5("EPSONWEB:EpsonProjector:") — the trailing colon is the blank password.
        assertEquals("e96d79a957fce65ef973d43f20d7cfb2", EpsonDigest.ha1("EPSONWEB", "", "EpsonProjector"))
        val challenge =
            EpsonDigest.Challenge(realm = "EpsonProjector", nonce = "abc123def456", qop = "auth")
        val header =
            EpsonDigest.authorization(
                "EPSONWEB",
                "",
                "GET",
                "/cgi-bin/Remote/directsend?IMPWR=ON",
                challenge,
                nc = 1,
                cnonce = "0123456789abcdef"
            )
        assertEquals(
            """Digest username="EPSONWEB", realm="EpsonProjector", nonce="abc123def456", """ +
                """uri="/cgi-bin/Remote/directsend?IMPWR=ON", response="04e5f14a61f947d49a25ba8aaa872ddc", """ +
                """qop=auth, nc=00000001, cnonce="0123456789abcdef", algorithm=MD5""",
            header
        )
        // Without qop the response hashes HA1:nonce:HA2.
        val plain =
            EpsonDigest.authorization(
                "EPSONWEB",
                "",
                "GET",
                "/cgi-bin/Remote/directsend?IMPWR=ON",
                EpsonDigest.Challenge(realm = "EpsonProjector", nonce = "abc123def456"),
                cnonce = "0123456789abcdef"
            )
        assertEquals(
            """Digest username="EPSONWEB", realm="EpsonProjector", nonce="abc123def456", """ +
                """uri="/cgi-bin/Remote/directsend?IMPWR=ON", response="c9923fc44e3c37e0f68c5de0ff738a9e", algorithm=MD5""",
            plain
        )
    }

    private fun unauthorized(
        challenge: String,
        request: Request =
            Request.Builder().url("http://192.168.0.101/cgi-bin/Remote/directsend?IMPWR=ON").build()
    ): Response = Response
        .Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(401)
        .message("Unauthorized")
        .header("WWW-Authenticate", challenge)
        .build()

    private fun challenge(nonce: String) = """Digest realm="EpsonProjector", nonce="$nonce", qop="auth", algorithm=MD5"""

    @Test
    fun `authenticator stops on the same nonce`() {
        val auth = EpsonDigestAuthenticator("EPSONWEB", "")
        val retry = auth.authenticate(null, unauthorized(challenge("n1")))
        assertNotNull(retry)
        assertEquals("/cgi-bin/Remote/directsend?IMPWR=ON", retry!!.url.encodedPath + "?" + retry.url.encodedQuery)
        assertTrue(retry.header("Authorization")!!.startsWith("Digest username=\"EPSONWEB\""))
        // The retry's own 401, with the same nonce, is not retried again.
        assertNull(auth.authenticate(null, unauthorized(challenge("n1"), request = retry)))
    }

    @Test
    fun `authenticator allows one fresh-nonce retry`() {
        val auth = EpsonDigestAuthenticator("EPSONWEB", "")
        val first = auth.authenticate(null, unauthorized(challenge("n1")))
        assertNotNull(first)
        // A fresh (stale) nonce on the retry earns one more attempt.
        val second = auth.authenticate(null, unauthorized(challenge("n2"), request = first!!))
        assertNotNull(second)
        assertTrue(second!!.header("Authorization")!!.contains("""nonce="n2""""))
    }

    @Test
    fun `authenticator stops on a third changing nonce`() {
        val auth = EpsonDigestAuthenticator("EPSONWEB", "")
        val first = auth.authenticate(null, unauthorized(challenge("n1")))
        assertNotNull(first)
        val second = auth.authenticate(null, unauthorized(challenge("n2"), request = first!!))
        assertNotNull(second)
        // A third, still-fresh nonce is past the one stale retry: stop.
        assertNull(auth.authenticate(null, unauthorized(challenge("n3"), request = second!!)))
    }

    @Test
    fun `authenticator retry state is per request, not shared`() {
        val auth = EpsonDigestAuthenticator("EPSONWEB", "")
        // Two independent initial requests may each retry the same first nonce.
        assertNotNull(auth.authenticate(null, unauthorized(challenge("n1"))))
        assertNotNull(auth.authenticate(null, unauthorized(challenge("n1"))))
    }
}
