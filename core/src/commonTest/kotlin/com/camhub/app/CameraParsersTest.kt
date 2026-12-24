package com.camhub.app

import com.camhub.app.integration.camera.withoutDelimiter
import com.camhub.app.integration.camera.DigestAuth
import com.camhub.app.integration.camera.MjpegFrameExtractor
import com.camhub.app.integration.camera.md5
import com.camhub.app.integration.camera.md5Hex
import com.camhub.app.integration.camera.Onvif
import com.camhub.app.integration.camera.OnvifFault
import com.camhub.app.integration.camera.hostPortOf
import com.camhub.app.integration.camera.multipartBoundary
import com.camhub.app.integration.camera.redactCredentials
import com.camhub.app.integration.camera.sha1
import com.camhub.app.integration.camera.splitCredentials
import com.camhub.app.integration.camera.toHex
import com.camhub.app.integration.camera.withCredentials
import com.camhub.app.integration.camera.wsPasswordDigest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Sha1Test {
    @Test fun fipsVectors() {
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", sha1(ByteArray(0)).toHex())
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", sha1("abc".encodeToByteArray()).toHex())
        assertEquals(
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1",
            sha1("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()).toHex(),
        )
        // Multi-block input (1000 bytes → 16 blocks).
        assertEquals("291e9a6c66994949b57ba5e650361e98fc36b1ba", sha1(ByteArray(1000) { 'a'.code.toByte() }).toHex())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test fun wsSecurityDigestMatchesReference() {
        // Reference: python base64(sha1(nonce + created + password)).
        val nonce = ByteArray(16) { it.toByte() }
        assertEquals("/tr7urTqYoBLTRfcWTwFz7Se3pk=", wsPasswordDigest(nonce, "2026-12-19T10:00:00Z", "cam123"))
        val header = Onvif.securityHeader("admin", "cam123", nonce, "2026-12-19T10:00:00Z")
        assertTrue("<Username>admin</Username>" in header)
        assertTrue(Base64.encode(nonce) in header)
        assertTrue("/tr7urTqYoBLTRfcWTwFz7Se3pk=" in header)
    }
}

class MjpegParserTest {
    /** Structurally valid JPEG: SOI, one APP0 segment, SOS, entropy data (no bare FF), EOI. */
    private fun fakeJpeg(seed: Int, size: Int = 300): ByteArray {
        val head = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, *ByteArray(14) { 0x11 },
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C, *ByteArray(10) { 0x22 },
        )
        val entropy = ByteArray(size - head.size - 2) { i -> ((i * 31 + seed) % 0xF0).toByte() }
        return head + entropy + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** JPEG whose APP1 (EXIF) carries a complete embedded thumbnail `FFD8 … FFD9`, and whose scan has FF00 + RST markers. */
    private fun exifJpeg(): ByteArray {
        val thumb = b(0xFF, 0xD8, 0xFF, 0xDA, 0x00, 0x04, 0x01, 0x02, 0x33, 0x44, 0xFF, 0xD9)
        val exif = "Exif".encodeToByteArray() + b(0, 0) + thumb
        val app1 = b(0xFF, 0xE1, (exif.size + 2) shr 8, (exif.size + 2) and 0xFF) + exif
        val sos = b(0xFF, 0xDA, 0x00, 0x08, 1, 2, 3, 4, 5, 6)
        val entropy = b(0x10, 0xFF, 0x00, 0x20, 0xFF, 0xD0, 0x30, 0xFF, 0xFF, 0xD1, 0x40)
        return b(0xFF, 0xD8) + app1 + sos + entropy + b(0xFF, 0xD9)
    }

    private fun multipart(frames: List<ByteArray>, boundary: String = "myboundary"): ByteArray {
        var out = ByteArray(0)
        frames.forEach { f ->
            out += "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.size}\r\n\r\n".encodeToByteArray()
            out += f
            out += "\r\n".encodeToByteArray()
        }
        return out
    }

    @Test fun splitsFramesDeliveredInOneChunk() {
        val frames = listOf(fakeJpeg(1), fakeJpeg(2, 500), fakeJpeg(3, 80))
        val got = MjpegFrameExtractor().feed(multipart(frames))
        assertEquals(3, got.size)
        frames.zip(got).forEach { (a, b) -> assertContentEquals(a, b) }
    }

    @Test fun splitsFramesAcrossTinyChunks() {
        val frames = listOf(fakeJpeg(7, 1200), fakeJpeg(8, 900))
        val stream = multipart(frames)
        // Every chunk size, including 1 byte (forces markers to straddle chunk edges).
        for (chunk in listOf(1, 2, 3, 7, 64, 1000)) {
            val ex = MjpegFrameExtractor()
            val got = stream.toList().chunked(chunk).flatMap { ex.feed(it.toByteArray()) }
            assertEquals(2, got.size, "chunk=$chunk")
            frames.zip(got).forEach { (a, b) -> assertContentEquals(a, b, "chunk=$chunk") }
        }
    }

    @Test fun ignoresGarbageAndKeepsPartialFrame() {
        val ex = MjpegFrameExtractor()
        val f = fakeJpeg(4)
        assertTrue(ex.feed("HTTP junk --b\r\n\r\n".encodeToByteArray() + f.copyOfRange(0, 100)).isEmpty())
        val got = ex.feed(f.copyOfRange(100, f.size))
        assertEquals(1, got.size)
        assertContentEquals(f, got.single())
    }

    @Test fun exifThumbnailDoesNotEndTheFrame() {
        val exif = exifJpeg()
        val next = fakeJpeg(9, 120)
        // Without Content-Length (raw / boundary-less) the structure walk must skip the thumbnail's FFD9.
        val raw = exif + "\r\n--b\r\n\r\n".encodeToByteArray() + next
        for (chunk in listOf(1, 2, 5, 17, 1000)) {
            val ex = MjpegFrameExtractor()
            val got = raw.toList().chunked(chunk).flatMap { ex.feed(it.toByteArray()) }
            assertEquals(2, got.size, "chunk=$chunk")
            assertContentEquals(exif, got[0], "chunk=$chunk")
            assertContentEquals(next, got[1], "chunk=$chunk")
        }
        // With a part Content-Length the declared size wins (and agrees).
        val got = MjpegFrameExtractor().feed(multipart(listOf(exif, next)))
        assertEquals(2, got.size)
        assertContentEquals(exif, got[0])
    }

    @Test fun wrongContentLengthFallsBackToStructure() {
        val exif = exifJpeg()
        val lying = "--b\r\nContent-Length: ${exif.size - 5}\r\n\r\n".encodeToByteArray() + exif + "\r\n".encodeToByteArray()
        val got = MjpegFrameExtractor().feed(lying)
        assertEquals(1, got.size)
        assertContentEquals(exif, got[0])
    }

    @Test fun boundaryFromContentType() {
        assertEquals("frame", multipartBoundary("multipart/x-mixed-replace; boundary=frame"))
        assertEquals("ipcam", multipartBoundary("multipart/x-mixed-replace;boundary=\"--ipcam\""))
        assertNull(multipartBoundary("image/jpeg"))
    }
}

class CameraUrlTest {
    @Test fun credentialsRoundTrip() {
        val u = withCredentials("rtsp://192.168.1.9:554/live", "admin", "p@ss:w/rd")
        assertEquals("rtsp://admin:p%40ss%3Aw%2Frd@192.168.1.9:554/live", u)
        assertEquals("rtsp://192.168.1.9:554/live", redactCredentials(u))
        // Already credentialed / no username → untouched.
        assertEquals(u, withCredentials(u, "x", "y"))
        assertEquals("http://h/v", withCredentials("http://h/v", "", "pw"))

        val c = splitCredentials("http://admin:p%40ss@10.0.0.5:8080/video?x=1")
        assertEquals("http://10.0.0.5:8080/video?x=1", c.url)
        assertEquals("admin", c.username)
        assertEquals("p@ss", c.password)
        assertNull(splitCredentials("http://10.0.0.5/snap.jpg").username)
    }

    @Test fun hostPort() {
        assertEquals("192.168.1.64" to 80, hostPortOf("http://192.168.1.64/onvif/device_service"))
        assertEquals("192.168.1.64" to 8000, hostPortOf("http://192.168.1.64:8000/onvif/device_service"))
        assertEquals("cam.local" to 554, hostPortOf("rtsp://u:p@cam.local/live"))
    }
}

class OnvifParserTest {
    private val capabilities = """
        <?xml version="1.0" encoding="UTF-8"?>
        <SOAP-ENV:Envelope xmlns:SOAP-ENV="http://www.w3.org/2003/05/soap-envelope" xmlns:tt="http://www.onvif.org/ver10/schema" xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
        <SOAP-ENV:Body><tds:GetCapabilitiesResponse><tds:Capabilities>
          <tt:Device><tt:XAddr>http://192.168.1.64/onvif/device_service</tt:XAddr></tt:Device>
          <tt:Media><tt:XAddr>http://192.168.1.64/onvif/Media</tt:XAddr><tt:StreamingCapabilities><tt:RTP_TCP>true</tt:RTP_TCP></tt:StreamingCapabilities></tt:Media>
        </tds:Capabilities></tds:GetCapabilitiesResponse></SOAP-ENV:Body></SOAP-ENV:Envelope>
    """.trimIndent()

    // Different vendor: default namespaces, no prefixes on some elements.
    private val profiles = """
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"><s:Body>
        <trt:GetProfilesResponse xmlns:trt="http://www.onvif.org/ver10/media/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema">
          <trt:Profiles fixed="true" token="Profile_1"><tt:Name>mainStream</tt:Name>
            <tt:VideoEncoderConfiguration token="V1"><tt:Name>v</tt:Name><tt:Encoding>H264</tt:Encoding>
              <tt:Resolution><tt:Width>2560</tt:Width><tt:Height>1440</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration>
            <tt:AudioEncoderConfiguration token="A1"><tt:Encoding>G711</tt:Encoding></tt:AudioEncoderConfiguration>
          </trt:Profiles>
          <Profiles token='Profile_2'><Name>subStream</Name>
            <VideoEncoderConfiguration><Encoding>H264</Encoding><Resolution><Width>640</Width><Height>360</Height></Resolution></VideoEncoderConfiguration>
          </Profiles>
        </trt:GetProfilesResponse></s:Body></s:Envelope>
    """.trimIndent()

    private val streamUri = """
        <env:Envelope xmlns:env="http://www.w3.org/2003/05/soap-envelope"><env:Body><ns2:GetStreamUriResponse xmlns:ns2="http://www.onvif.org/ver10/media/wsdl" xmlns:ns3="http://www.onvif.org/ver10/schema">
        <ns2:MediaUri><ns3:Uri>rtsp://192.168.1.64:554/Streaming/Channels/101?transportmode=unicast&amp;profile=Profile_1</ns3:Uri><ns3:InvalidAfterConnect>false</ns3:InvalidAfterConnect></ns2:MediaUri>
        </ns2:GetStreamUriResponse></env:Body></env:Envelope>
    """.trimIndent()

    @Test fun mediaXAddr() = assertEquals("http://192.168.1.64/onvif/Media", Onvif.parseMediaXAddr(capabilities))

    @Test fun profilesAcrossNamespaceStyles() {
        val p = Onvif.parseProfiles(profiles)
        assertEquals(listOf("Profile_1", "Profile_2"), p.map { it.token })
        assertEquals("mainStream", p[0].name)
        assertEquals(2560, p[0].width); assertEquals(1440, p[0].height); assertEquals("H264", p[0].encoding)
        assertTrue(p[0].hasAudio)
        assertFalse(p[1].hasAudio)
        assertEquals(640, p[1].width)
    }

    @Test fun streamUriIsUnescaped() = assertEquals(
        "rtsp://192.168.1.64:554/Streaming/Channels/101?transportmode=unicast&profile=Profile_1", Onvif.parseUri(streamUri),
    )

    @Test fun faultsAreRaised() {
        val fault = """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:ter="http://www.onvif.org/ver10/error"><s:Body><s:Fault>
            <s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>ter:NotAuthorized</s:Value></s:Subcode></s:Code>
            <s:Reason><s:Text xml:lang="en">Sender not Authorized</s:Text></s:Reason></s:Fault></s:Body></s:Envelope>"""
        val e = assertFailsWith<OnvifFault> { Onvif.checkFault(fault) }
        assertTrue(e.notAuthorized)
        Onvif.checkFault(streamUri) // no fault → no throw
    }

    @Test fun systemDateAndTime() {
        val xml = """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"><s:Body><tds:GetSystemDateAndTimeResponse xmlns:tds="x" xmlns:tt="y"><tds:SystemDateAndTime>
            <tt:DateTimeType>NTP</tt:DateTimeType><tt:UTCDateTime><tt:Time><tt:Hour>7</tt:Hour><tt:Minute>5</tt:Minute><tt:Second>9</tt:Second></tt:Time>
            <tt:Date><tt:Year>2026</tt:Year><tt:Month>12</tt:Month><tt:Day>1</tt:Day></tt:Date></tt:UTCDateTime>
            <tt:LocalDateTime><tt:Time><tt:Hour>10</tt:Hour><tt:Minute>5</tt:Minute><tt:Second>9</tt:Second></tt:Time><tt:Date><tt:Year>2026</tt:Year><tt:Month>12</tt:Month><tt:Day>1</tt:Day></tt:Date></tt:LocalDateTime>
            </tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse></s:Body></s:Envelope>"""
        assertEquals("2026-12-01T07:05:09Z", Onvif.parseUtcDateTime(xml))
    }

    @Test fun wsDiscoveryProbeMatches() {
        val reply = """<?xml version="1.0" encoding="UTF-8"?><SOAP-ENV:Envelope xmlns:SOAP-ENV="http://www.w3.org/2003/05/soap-envelope" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:wsadis="http://schemas.xmlsoap.org/ws/2004/08/addressing">
            <SOAP-ENV:Body><d:ProbeMatches><d:ProbeMatch>
            <wsadis:EndpointReference><wsadis:Address>urn:uuid:4d454930-0000-1000-8000-bcbac2c3d4e5</wsadis:Address></wsadis:EndpointReference>
            <d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types>
            <d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/Front%20Door onvif://www.onvif.org/hardware/DS-2CD2043G2-I</d:Scopes>
            <d:XAddrs>http://192.168.1.64:8000/onvif/device_service http://[fe80::1]/onvif/device_service</d:XAddrs>
            <d:MetadataVersion>1</d:MetadataVersion></d:ProbeMatch></d:ProbeMatches></SOAP-ENV:Body></SOAP-ENV:Envelope>"""
        val m = Onvif.parseProbeMatches(reply).single()
        assertEquals("Front Door", m.name)
        assertEquals("DS-2CD2043G2-I", m.hardware)
        assertEquals("192.168.1.64", m.host)
        assertEquals(8000, m.port)
        assertTrue("NetworkVideoTransmitter" in Onvif.probeMessage("1234"))
    }
}

class Md5DigestTest {
    @Test fun rfc1321Vectors() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5(ByteArray(0)).toHex())
        assertEquals("0cc175b9c0f1b6a831c399e269772661", md5Hex("a"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", md5Hex("abc"))
        assertEquals("f96b697d7cb7938d525a2f31aaf161d0", md5Hex("message digest"))
        assertEquals("c3fcd3d76192e4007dfb496cca67e13b", md5Hex("abcdefghijklmnopqrstuvwxyz"))
        assertEquals("d174ab98d277d9f5a5611c2c9f419d9f", md5Hex("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"))
        assertEquals("57edf4a22be3c955ac49da2e2107b67a", md5Hex("1234567890".repeat(8)))
        // Padding edge cases around the 55/56/64-byte boundaries.
        assertEquals("ef1772b6dff9a122358552954ad0df65", md5Hex("a".repeat(55)))
        assertEquals("3b0c8ac703f828b04c6c197006d17218", md5Hex("a".repeat(56)))
        assertEquals("014842d480b571495a4a0363793f7367", md5Hex("a".repeat(64)))
    }

    @Test fun rfc2617ExampleResponse() {
        val c = DigestAuth.parseChallenge(
            """Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41"""",
        )!!
        assertEquals("testrealm@host.com", c.realm)
        assertEquals(listOf("auth", "auth-int"), c.qop)
        val h = DigestAuth.authorization(c, "Mufasa", "Circle Of Life", "GET", "/dir/index.html", cnonce = "0a4f113b")
        assertTrue("""response="6629fae49393a05397450978507c4ef1"""" in h, h)
        assertTrue("""username="Mufasa"""" in h && "qop=auth," in h && "nc=00000001" in h && """opaque="5ccc069c403ebaf9f0171e9517f40e41"""" in h, h)
    }

    @Test fun legacyDigestWithoutQop() {
        // RFC 2069 style: response = MD5(HA1:nonce:HA2), no nc/cnonce.
        val c = DigestAuth.parseChallenge("Digest realm=cam, nonce=abc123")!!
        val h = DigestAuth.authorization(c, "admin", "cam123", "GET", "/snap.jpg", cnonce = "x")
        val ha1 = md5Hex("admin:cam:cam123"); val ha2 = md5Hex("GET:/snap.jpg")
        assertTrue("""response="${md5Hex("$ha1:abc123:$ha2")}"""" in h, h)
        assertFalse("cnonce" in h)
    }

    @Test fun nonDigestOrUnsupportedChallengesAreIgnored() {
        assertNull(DigestAuth.parseChallenge("Basic realm=\"x\""))
        assertNull(DigestAuth.parseChallenge("Digest realm=\"x\", nonce=\"n\", algorithm=SHA-256"))
        assertNull(DigestAuth.parseChallenge("Digest realm=\"x\""))
    }

    @Test
    fun picturesBeginWithTheirParameterSets() {
        fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        val sps = bytes(0, 0, 0, 1, 0x67, 1, 2, 3)
        assertContentEquals(sps, withoutDelimiter(bytes(0, 0, 0, 1, 9, 0xF0) + sps))
        assertContentEquals(sps, withoutDelimiter(bytes(0, 0, 1, 9, 0xF0) + sps))
        assertContentEquals(sps, withoutDelimiter(sps))
    }
}
