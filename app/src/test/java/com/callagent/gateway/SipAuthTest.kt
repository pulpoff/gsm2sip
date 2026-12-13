package com.callagent.gateway

import com.callagent.gateway.sip.SipAuth
import com.callagent.gateway.sip.SipMessage
import org.junit.Assert.*
import org.junit.Test

class SipAuthTest {

    private fun challenge(header: String): SipAuth.AuthParams? {
        val raw = "SIP/2.0 401 Unauthorized\r\nCall-ID: x\r\nWWW-Authenticate: $header\r\n\r\n"
        return SipAuth.parseChallenge(SipMessage.parse(raw)!!)
    }

    @Test fun rfc2617ExampleWithQop() {
        // RFC 2617 §3.5: the response the RFC itself computes.
        val p = SipAuth.AuthParams("testrealm@host.com", "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            "5ccc069c403ebaf9f0171e9517f40e41", "auth,auth-int")
        val h = SipAuth.buildAuthHeader("GET", "/dir/index.html", "Mufasa", "Circle Of Life", p,
            cnonce = "0a4f113b")
        assertTrue(h, h.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(h, h.contains("qop=auth, nc=00000001, cnonce=\"0a4f113b\""))
    }

    @Test fun withoutQopKeepsThe2069Form() {
        val p = SipAuth.AuthParams("asterisk", "abc", null, null)
        val h = SipAuth.buildAuthHeader("REGISTER", "sip:srv", "100", "pw", p)
        assertFalse(h, h.contains("qop"))
        assertFalse(h, h.contains("cnonce"))
        // RFC 2069 response: MD5(HA1:nonce:HA2)
        fun md5(s: String) = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val expect = md5("${md5("100:asterisk:pw")}:abc:${md5("REGISTER:sip:srv")}")
        assertTrue(h, h.contains("response=\"$expect\""))
    }

    @Test fun authIntAloneIsNotAnswered() {
        val p = SipAuth.AuthParams("r", "n", null, "auth-int")
        assertFalse(SipAuth.buildAuthHeader("REGISTER", "sip:s", "u", "p", p).contains("cnonce"))
    }

    @Test fun cnonceIsFreshPerHeader() {
        val p = SipAuth.AuthParams("r", "n", null, "auth")
        val a = SipAuth.buildAuthHeader("REGISTER", "sip:s", "u", "p", p)
        val b = SipAuth.buildAuthHeader("REGISTER", "sip:s", "u", "p", p)
        assertNotEquals(a, b)
    }

    @Test fun commaInsideQuotesStaysInTheValue() {
        val p = challenge("Digest realm=\"a,b\", nonce=\"x,y\", qop=\"auth,auth-int\", opaque=\"o\"")!!
        assertEquals("a,b", p.realm)
        assertEquals("x,y", p.nonce)
        assertEquals("auth,auth-int", p.qop)
        assertEquals("o", p.opaque)
    }

    @Test fun spacingAndUnquotedValuesAreAccepted() {
        val p = challenge("Digest   realm = \"asterisk\" ,nonce=\"n1\",algorithm=MD5,qop=auth")!!
        assertEquals("asterisk", p.realm)
        assertEquals("n1", p.nonce)
        assertEquals("auth", p.qop)
    }

    @Test fun notDigestIsRejected() {
        assertNull(challenge("Basic realm=\"x\""))
    }
}
