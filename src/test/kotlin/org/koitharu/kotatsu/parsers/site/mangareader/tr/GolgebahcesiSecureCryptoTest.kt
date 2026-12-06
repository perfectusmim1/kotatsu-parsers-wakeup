package org.koitharu.kotatsu.parsers.site.mangareader.tr

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContextMock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

internal class GolgebahcesiSecureCryptoTest {

	@Test
	fun decryptKalinkaMatchesLiveWasmOutput() {
		val nonceB64u = "m4A0s6hRjMvWpn5t1GZsyQ"
		val ctB64u =
			"vWKDyUTHgx20s-foXCZCfssx_B-uiylTpyM94psrHoXhla7VpdxU9cAa2bapseGNgUVVzkW5JZGtTWQ2qmAdafrmcyTW7k51BigRuKkyurt8ANKIzyF1P6rh33-HXmpHa8XWB_f3O0856-h7D85QUQU4UYK3DKlVCTUia9B4vuIRMuEX9hRp22-lkaoZ6SMMQrcHgrQmrpcso16lfQNvYxqvQ8PevBzz-hNcnXr8SWoPFzA6-lxMGS9QsTH2lkFbaQvkJ60fBuArVyyo5RraS_T-GtHzLd0JG42_I0sBIa6IBGt52ZKSKzgwGmUy5kDkyRGd-Q7yw907evJwzRD4f-hJVCzdcqM7fSLTkMDy72PeNPyi56UnC_XgNbRE-kSh9B5y3PTleAtbeOth4AqbmbbQ18gDfoDl_ALx7sb69DQJj_wg8cWXMCPreFcF00RKqibVIG9cjA2yHlPrYUkRqvoLfI1W8remkItIQTqqTGLB9y8cPkP0ejNqK6XOvEFegSEgPsejfNXxzRJnisHEG5tWrqQV"
		val expectedPlain =
			"""{"system":"secure","enc":true,"ic":true,"wk":"DVoGXWfIKXkMwh95FlQmCvwPm7C-zW5l1gi7EXcwFVVAgLqpyAplUbs2iqU-X9Mj","ek":"BP7AvJBGz9oIT1udord3cjPoA9rE9agMO_paAq2_6Y0w53LDriqIqMHspXTjIpeCYOci6UjMHJWu2OOd-NZw4Fg","iv":"LzQ4UHPSOgA7U780","pages":[{"index":1,"url":"https://cdn.golgebahcesi.com/p1.enc","width":800,"height":1200},{"index":2,"url":"https://cdn.golgebahcesi.com/p2.enc","width":800,"height":1200}]}"""

		val actual = GolgebahcesiSecureCrypto.decryptKalinka(nonceB64u, ctB64u)
		assertEquals(expectedPlain, actual)
	}

	@Test
	fun extractKalinkaKeyFromWasmDataSegmentMatchesStaticSlot2Key() {
		val seg0 = hexToBytes(
			"66c312c50fcb3c8b93ef9afe6320eb3b71ac6d8830c1e2d8e3fbedf1ebfba812" +
				"5eb0fee3d4fe2194a3146018885cb56b8462e38bee744705ba5474742b888de0" +
				"6fa67218acd2ae14b660a47e7caf7c319b8cd23601b3fc75bff913eb3860c49b" +
				"a5b38c8e6ac3a52dada3055ea54e0de3597cb4d508e2b34c2157074c2a9923a2",
		)
		val minimalWasm = buildMinimalWasmWithDataSegment(seg0)
		val extracted = GolgebahcesiSecureCrypto.extractKalinkaSlot2KeyFromWasm(minimalWasm)
		assertNotNull(extracted)
		val expectedSlot2 = hexToBytes("36f3217f74b0331e2c0cae4423eb27e0ec5a8f04e2a50ecdc4b2a3a507bea2af")
		assertArrayEquals(expectedSlot2, extracted)
	}

	@Test
	fun unwrapCkMatchesNodeEcdhHkdfAesGcmHmacVector() {
		val kf = KeyFactory.getInstance("EC")
		val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(
			"MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgCwX8Kl1pdygQBks7uqb4uUY9X5VZQ8GQxi8enz8owJehRANCAATvhN5fJBKLot6yqeAOG8Qe66IhK7dKW+sQiVyMUpkAXd0A70iSmgxx0YZl13eT9lZBwaFtguLz4wAdC2+qSm/+",
		)))
		val pubRaw = Base64.getDecoder().decode(
			"BO+E3l8kEoui3rKp4A4bxB7roiErt0pb6xCJXIxSmQBd3QDvSJKaDHHRhmXXd5P2VkHBoW2C4vPjAB0Lb6pKb/4=",
		)
		val ecParams = AlgorithmParameters.getInstance("EC").apply {
			init(ECGenParameterSpec("secp256r1"))
		}.getParameterSpec(ECParameterSpec::class.java)
		val pub = kf.generatePublic(
			ECPublicKeySpec(
				ECPoint(
					BigInteger(1, pubRaw.copyOfRange(1, 33)),
					BigInteger(1, pubRaw.copyOfRange(33, 65)),
				),
				ecParams,
			),
		) as ECPublicKey

		val ck = GolgebahcesiSecureCrypto.unwrapCk(
			privateKey = priv,
			wkB64u = "UF0hvgrKDYTAZ5BoJLVaxEMk_qbOuMsTJu5g66KOoLXSEATAWtJtcy_VpvzmWuJd",
			ekB64u = "BGvWg0hnvQTV2iG9wpUM30vP7_F32toQ259Bs4Ma9tcv24fEfMgj0GlfsOCzngIv-Snyic-hmHbrpuK2q-SIhtk",
			ivB64u = "LzQ4UHPSOgA7U780",
			clientPubForParams = pub,
		)
		assertEquals("nl9j95yBP0Of0bohISoIOhznGhew-GXcT84k2w9NWiM", GolgebahcesiSecureCrypto.base64UrlEncode(ck))
	}

	@Test
	fun decryptIdecImageMatchesWasmBothCoupledAndUncoupledAndRejectsTamper() {
		val ck = GolgebahcesiSecureCrypto.base64UrlDecode("nl9j95yBP0Of0bohISoIOhznGhew-GXcT84k2w9NWiM")

		val coupledEnc = Base64.getDecoder().decode(
			"xGd6UbzcRsVPKMoxfnJkDI3B432WbrIJeTYoCpSwVObevV8zg7N51xwL5eq0gQjsST+AvFQq7+Dvqw3KMcuHJlQLO0ogYjqyTRpyvhbHNjTy1m4DaXW569MbR0+7zbtrsCL2116x8f4NI2w7hAbFyo0WWUtaJUXTA8DXpoufmUTJU4hOzVMyia7EoA7pspdHKdpNxClW7gzad44GZOXHSPRixrE7",
		)
		val coupledExpected = Base64.getDecoder().decode(
			"UklGRgAAAABXRUJQVlA4IFZQgT6y2ErHa8iPHydizeZEv1guFhg9xFGywk3lXYW53AsRoWXvXKJrjmdu7oqZPNWxoGmbRJbSmB/ZZsbv3IhCAMmENpk8sP4R0//0K1HOVsH3/E4oF+hApcYPj7BBhTQ+jVLaAF839IGKTsO/PcXe6F2wT9BTmjQ=",
		)
		assertArrayEquals(coupledExpected, GolgebahcesiSecureCrypto.decryptIdecImage(coupledEnc, ck, coupled = true))

		val uncoupledEnc = Base64.getDecoder().decode(
			"50va9sM6hLxpS5iMaHOXMTjIr/hsfzRt0qaj7cwrFflZAWaoY/1JQK+0HqFStCrvZoWxw4VOxJoZJ3/GXr/VbsP6TdOHGXCgEePYtSaeMa15C1uQBVyoieyKTdgj",
		)
		val uncoupledExpected = Base64.getDecoder().decode(
			"wolQTkcNChoKKnlDAxaWtidUnYLypI9s/rYcG6YV2y5q6fmBTHntaHN9mA+pDfrSbQTFhh/IbaA2r6rXiAKNN+8=",
		)
		assertArrayEquals(uncoupledExpected, GolgebahcesiSecureCrypto.decryptIdecImage(uncoupledEnc, ck, coupled = false))

		// Flip a byte in the ciphertext and verify integrity failure
		val tampered = coupledEnc.copyOf()
		tampered[20] = (tampered[20].toInt() xor 0x01).toByte()
		assertThrows(IOException::class.java) {
			GolgebahcesiSecureCrypto.decryptIdecImage(tampered, ck, coupled = true)
		}
	}

	@Test
	fun solvePowAndSignalXorAreValid() {
		val nonce = "test-nonce.10"
		val bits = 10
		val ctr = GolgebahcesiSecureCrypto.solvePow(nonce, bits)
		val hash = MessageDigest.getInstance("SHA-256").digest("$nonce:$ctr".toByteArray(Charsets.UTF_8))
		var zeros = 0
		for (b in hash) {
			val u = b.toInt() and 0xFF
			if (u == 0) zeros += 8 else {
				zeros += Integer.numberOfLeadingZeros(u) - 24
				break
			}
		}
		assertTrue(zeros >= bits)

		val signals = """{"v":1,"s":{"sw":412},"b":{"ua":"TestAgent"},"i":{"wd":false},"t":100}"""
		val enc = GolgebahcesiSecureCrypto.encryptDevidSignals(nonce, signals)
		val decodedBytes = GolgebahcesiSecureCrypto.base64UrlDecode(enc)
		val plain = ByteArray(decodedBytes.size)
		for (blk in 0..(decodedBytes.size - 1) / 32) {
			val ks = MessageDigest.getInstance("SHA-256").digest("devid:ks|$nonce|$blk".toByteArray(Charsets.UTF_8))
			val off = blk * 32
			for (i in 0 until minOf(32, decodedBytes.size - off)) {
				plain[off + i] = (decodedBytes[off + i].toInt() xor ks[i].toInt()).toByte()
			}
		}
		assertEquals(signals, plain.toString(Charsets.UTF_8))
	}

	@Test
	fun interceptorDecryptsEncryptedPageAndSniffsWebpMimeType() {
		val parser = Golgebahcesi(MangaLoaderContextMock)
		val ckB64u = "nl9j95yBP0Of0bohISoIOhznGhew-GXcT84k2w9NWiM"
		val coupledEnc = Base64.getDecoder().decode(
			"xGd6UbzcRsVPKMoxfnJkDI3B432WbrIJeTYoCpSwVObevV8zg7N51xwL5eq0gQjsST+AvFQq7+Dvqw3KMcuHJlQLO0ogYjqyTRpyvhbHNjTy1m4DaXW569MbR0+7zbtrsCL2116x8f4NI2w7hAbFyo0WWUtaJUXTA8DXpoufmUTJU4hOzVMyia7EoA7pspdHKdpNxClW7gzad44GZOXHSPRixrE7",
		)
		val expectedPlain = Base64.getDecoder().decode(
			"UklGRgAAAABXRUJQVlA4IFZQgT6y2ErHa8iPHydizeZEv1guFhg9xFGywk3lXYW53AsRoWXvXKJrjmdu7oqZPNWxoGmbRJbSmB/ZZsbv3IhCAMmENpk8sP4R0//0K1HOVsH3/E4oF+hApcYPj7BBhTQ+jVLaAF839IGKTsO/PcXe6F2wT9BTmjQ=",
		)

		val req = Request.Builder()
			.url("https://cdn.golgebahcesi.com/chapters/test/1.enc#gb_enc=$ckB64u.1")
			.get()
			.build()
		val chain = FakeChain(req) { r ->
			Response.Builder()
				.request(r)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.header("Content-Length", coupledEnc.size.toString())
				.body(coupledEnc.toResponseBody("application/octet-stream".toMediaType()))
				.build()
		}

		val intercepted = parser.intercept(chain)
		intercepted.use { res ->
			assertEquals("image/webp", res.body.contentType()?.toString())
			assertArrayEquals(expectedPlain, res.body.bytes())
		}
	}

	private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
		hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
	}

	private fun buildMinimalWasmWithDataSegment(segBytes: ByteArray): ByteArray {
		val segPayload = ByteArrayOutputStream().apply {
			write(1) // segment count = 1
			write(0) // mode = 0 (active)
			write(0x41); write(0x80); write(0x80); write(0x40); write(0x0B) // i32.const 1048576; end
			writeVarUInt(this, segBytes.size)
			write(segBytes)
		}.toByteArray()
		return ByteArrayOutputStream().apply {
			write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
			write(11) // data section
			writeVarUInt(this, segPayload.size)
			write(segPayload)
		}.toByteArray()
	}

	private fun writeVarUInt(out: ByteArrayOutputStream, value: Int) {
		var v = value
		while (true) {
			val b = v and 0x7F
			v = v ushr 7
			if (v == 0) {
				out.write(b)
				return
			} else {
				out.write(b or 0x80)
			}
		}
	}

	private class FakeChain(
		private val req: Request,
		private val responder: (Request) -> Response,
	) : Interceptor.Chain {
		override fun request(): Request = req
		override fun proceed(request: Request): Response = responder(request)
		override fun connection(): Connection? = null
		override fun call(): Call = throw UnsupportedOperationException()
		override fun connectTimeoutMillis(): Int = 10_000
		override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
		override fun readTimeoutMillis(): Int = 10_000
		override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
		override fun writeTimeoutMillis(): Int = 10_000
		override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
	}
}
