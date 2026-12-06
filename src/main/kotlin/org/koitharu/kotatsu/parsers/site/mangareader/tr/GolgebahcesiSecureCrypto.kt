package org.koitharu.kotatsu.parsers.site.mangareader.tr

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.koitharu.kotatsu.parsers.site.madara.en.theblank.ChaCha20
import org.koitharu.kotatsu.parsers.site.madara.en.theblank.Poly1305
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object GolgebahcesiSecureCrypto {

	private val WRAP_INFO = "asura-reader-wk-v1".toByteArray(Charsets.UTF_8)
	private val CK_INFO = "asura-ck-v1".toByteArray(Charsets.UTF_8)
	private val MASK_INPUT = "asura-mask-v1".toByteArray(Charsets.UTF_8)
	private val ZERO_SALT = ByteArray(32)
	private val ZERO_PAD_16 = ByteArray(16)

	// Verified against live /_kalinka?v=75ee3db25f6e (_hs5_d9x slot 2 with h0..h3=0)
	private val DEFAULT_KALINKA_KEY = hexToBytes(
		"36f3217f74b0331e2c0cae4423eb27e0ec5a8f04e2a50ecdc4b2a3a507bea2af",
	)

	// Verified against live worker_image integHash("a:N|b:N|c:N|d:N|e:N|f:N")
	private val HWORKER_HASH = hexToBytes(
		"a9852510fd84fd807a522038e8088930a01e1c9d77caf4ccb162bde7f815d948",
	)

	fun base64UrlEncode(data: ByteArray): String {
		return data.toByteString().base64Url().trimEnd('=')
	}

	fun base64UrlDecode(encoded: String): ByteArray {
		val clean = encoded.trim()
			.replace('-', '+')
			.replace('_', '/')
		val padLen = (clean.length + 3) % 4
		val padded = clean + "===".substring(padLen)
		return padded.decodeBase64()?.toByteArray()
			?: throw IllegalArgumentException("Invalid base64url input")
	}

	fun solvePow(nonce: String, bits: Int): String {
		if (bits <= 0) return ""
		require(bits <= 30) { "Unsupported PoW difficulty: $bits" }
		val digest = MessageDigest.getInstance("SHA-256")
		val prefix = "$nonce:".toByteArray(Charsets.UTF_8)
		var counter = 0L
		while (true) {
			digest.reset()
			digest.update(prefix)
			digest.update(counter.toString().toByteArray(Charsets.US_ASCII))
			val hash = digest.digest()
			if (leadingZeroBits(hash) >= bits) {
				return counter.toString()
			}
			counter++
		}
	}

	fun encryptDevidSignals(nonce: String, signalsJson: String): String {
		val plain = signalsJson.toByteArray(Charsets.UTF_8)
		val out = ByteArray(plain.size)
		val digest = MessageDigest.getInstance("SHA-256")
		var offset = 0
		var blockIndex = 0
		while (offset < plain.size) {
			digest.reset()
			digest.update("devid:ks|$nonce|$blockIndex".toByteArray(Charsets.UTF_8))
			val keystream = digest.digest()
			val limit = minOf(32, plain.size - offset)
			for (i in 0 until limit) {
				out[offset + i] = (plain[offset + i].toInt() xor keystream[i].toInt()).toByte()
			}
			offset += 32
			blockIndex++
		}
		return base64UrlEncode(out)
	}

	fun generateEcdhP256KeyPair(): KeyPair {
		val gen = KeyPairGenerator.getInstance("EC")
		gen.initialize(ECGenParameterSpec("secp256r1"))
		return gen.generateKeyPair()
	}

	fun encodeUncompressedP256PublicKey(publicKey: ECPublicKey): String {
		val w = publicKey.w
		val encoded = ByteArray(65)
		encoded[0] = 0x04
		w.affineX.toUnsignedFixedBytes(32).copyInto(encoded, destinationOffset = 1)
		w.affineY.toUnsignedFixedBytes(32).copyInto(encoded, destinationOffset = 33)
		return base64UrlEncode(encoded)
	}

	fun unwrapCk(
		privateKey: PrivateKey,
		wkB64u: String,
		ekB64u: String,
		ivB64u: String,
		clientPubForParams: ECPublicKey,
	): ByteArray {
		val ekRaw = base64UrlDecode(ekB64u)
		require(ekRaw.size == 65 && ekRaw[0] == 0x04.toByte()) {
			"Invalid ephemeral public key length: ${ekRaw.size}"
		}
		val x = BigInteger(1, ekRaw.copyOfRange(1, 33))
		val y = BigInteger(1, ekRaw.copyOfRange(33, 65))
		val serverPub = KeyFactory.getInstance("EC")
			.generatePublic(ECPublicKeySpec(ECPoint(x, y), clientPubForParams.params))

		val agreement = KeyAgreement.getInstance("ECDH")
		agreement.init(privateKey)
		agreement.doPhase(serverPub, true)
		val rawSecret = agreement.generateSecret()
		val sharedSecret = if (rawSecret.size == 32) {
			rawSecret
		} else {
			BigInteger(1, rawSecret).toUnsignedFixedBytes(32)
		}

		// HKDF-SHA256 (salt = 32 zero bytes, info = "asura-reader-wk-v1", length = 32 bytes)
		val prk = hmacSha256(ZERO_SALT, sharedSecret)
		val wrapKey = hmacSha256(prk, WRAP_INFO + byteArrayOf(0x01))

		val iv = base64UrlDecode(ivB64u)
		val wkCipher = base64UrlDecode(wkB64u)
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(wrapKey, "AES"), GCMParameterSpec(128, iv))
		val masked = cipher.doFinal(wkCipher)
		require(masked.size == 32) { "Unexpected unwrapped ck length: ${masked.size}" }

		val mask = MessageDigest.getInstance("SHA-256").digest(MASK_INPUT)
		val hmacKey = ByteArray(32)
		for (i in 0 until 32) {
			hmacKey[i] = (masked[i].toInt() xor mask[i].toInt()).toByte()
		}
		return hmacSha256(hmacKey, CK_INFO)
	}

	fun decryptKalinka(
		nonceB64u: String,
		ctB64u: String,
		slotKey: ByteArray? = null,
	): String {
		val nonce = base64UrlDecode(nonceB64u)
		val ct = base64UrlDecode(ctB64u)
		val key = slotKey ?: DEFAULT_KALINKA_KEY
		val mac0 = hmacSha256(key, nonce)
		val plain = ByteArray(ct.size)
		val ctrInput = ByteArray(nonce.size + 4)
		nonce.copyInto(ctrInput)

		var offset = 0
		var blockIndex = 0
		while (offset < ct.size) {
			ctrInput[nonce.size] = ((blockIndex ushr 24) and 0xFF).toByte()
			ctrInput[nonce.size + 1] = ((blockIndex ushr 16) and 0xFF).toByte()
			ctrInput[nonce.size + 2] = ((blockIndex ushr 8) and 0xFF).toByte()
			ctrInput[nonce.size + 3] = (blockIndex and 0xFF).toByte()
			val ks = hmacSha256(mac0, ctrInput)
			val limit = minOf(32, ct.size - offset)
			for (i in 0 until limit) {
				plain[offset + i] = (ct[offset + i].toInt() xor ks[i].toInt()).toByte()
			}
			offset += 32
			blockIndex++
		}
		return plain.toString(Charsets.UTF_8)
	}

	fun extractKalinkaSlot2KeyFromWasm(wasmBytes: ByteArray): ByteArray? {
		if (wasmBytes.size < 8 ||
			wasmBytes[0] != 0x00.toByte() ||
			wasmBytes[1] != 'a'.code.toByte() ||
			wasmBytes[2] != 's'.code.toByte() ||
			wasmBytes[3] != 'm'.code.toByte()
		) {
			return null
		}
		var pos = 8
		while (pos < wasmBytes.size) {
			val sectionId = wasmBytes[pos++].toInt() and 0xFF
			val (sectionLen, nextPos) = readVarUInt32(wasmBytes, pos) ?: return null
			if (sectionId == 11) {
				var i = nextPos
				val (segCount, i1) = readVarUInt32(wasmBytes, i) ?: return null
				if (segCount <= 0) return null
				val (_, i2) = readVarUInt32(wasmBytes, i1) ?: return null
				i = i2
				while (i < wasmBytes.size && (wasmBytes[i].toInt() and 0xFF) != 0x0B) {
					i++
				}
				if (i >= wasmBytes.size) return null
				i++ // skip 0x0B end opcode
				val (dataLen, dataStart) = readVarUInt32(wasmBytes, i) ?: return null
				if (dataLen < 0x80 || dataStart + 0x80 > wasmBytes.size) return null
				return computeKalinkaSlot2(wasmBytes, dataStart)
			}
			pos = nextPos + sectionLen
		}
		return null
	}

	private fun computeKalinkaSlot2(wasmBytes: ByteArray, segStart: Int): ByteArray {
		val slot2 = ByteArray(32)
		for (i in 0 until 32) {
			val s20 = wasmBytes[segStart + 0x20 + i].toInt() and 0xFF
			val s40 = wasmBytes[segStart + 0x40 + i].toInt() and 0xFF
			val s60 = wasmBytes[segStart + 0x60 + i].toInt() and 0xFF
			val v9 = s40 xor s20
			val r = i % 7
			val shl = (r + 1) and 7
			val shr = r xor 7
			val rot = (v9 shl shl) or (v9 ushr shr)
			val x1 = s60 xor rot
			val x2 = (i * 27) xor -91
			slot2[i] = ((x1 + x2) xor 0x5A).toByte()
		}
		return slot2
	}

	fun decryptIdecImage(
		encryptedPayload: ByteArray,
		ck: ByteArray,
		coupled: Boolean,
	): ByteArray {
		if (encryptedPayload.size < 28) {
			throw IOException("Encrypted image payload too short: ${encryptedPayload.size}")
		}
		if (ck.size != 32) {
			throw IOException("Invalid content key length: ${ck.size}")
		}
		val effectiveKey = if (coupled) {
			ByteArray(32) { idx -> (ck[idx].toInt() xor HWORKER_HASH[idx].toInt()).toByte() }
		} else {
			ck
		}
		val nonce = encryptedPayload.copyOfRange(0, 12)
		val ctLen = encryptedPayload.size - 28
		val ciphertext = encryptedPayload.copyOfRange(12, 12 + ctLen)
		val providedTag = encryptedPayload.copyOfRange(12 + ctLen, encryptedPayload.size)

		// RFC 8439 §2.8 AEAD_CHACHA20_POLY1305 (AAD is empty)
		val polyOneTimeKey = ByteArray(32)
		ChaCha20.streamIETF(polyOneTimeKey, 32, nonce, effectiveKey)

		val polyState = Poly1305.State()
		Poly1305.init(polyState, polyOneTimeKey)
		Poly1305.update(polyState, ciphertext, 0, ctLen)
		val remainder = ctLen and 0x0F
		if (remainder != 0) {
			Poly1305.update(polyState, ZERO_PAD_16, 0, 16 - remainder)
		}
		val lengthsBlock = ByteArray(16)
		val len64 = ctLen.toLong()
		for (i in 0 until 8) {
			lengthsBlock[8 + i] = ((len64 ushr (i * 8)) and 0xFF).toByte()
		}
		Poly1305.update(polyState, lengthsBlock, 0, 16)

		val computedTag = ByteArray(16)
		Poly1305.finalizeMAC(polyState, computedTag)
		if (!MessageDigest.isEqual(computedTag, providedTag)) {
			throw IOException("Image integrity check failed")
		}

		val plain = ByteArray(ctLen)
		ChaCha20.streamIETFXorIC(plain, ciphertext, ctLen, nonce, 1, effectiveKey)
		return plain
	}

	fun sniffImageMediaType(bytes: ByteArray): String? = when {
		bytes.size >= 12 &&
			bytes[0] == 'R'.code.toByte() &&
			bytes[1] == 'I'.code.toByte() &&
			bytes[2] == 'F'.code.toByte() &&
			bytes[3] == 'F'.code.toByte() &&
			bytes[8] == 'W'.code.toByte() &&
			bytes[9] == 'E'.code.toByte() &&
			bytes[10] == 'B'.code.toByte() &&
			bytes[11] == 'P'.code.toByte() -> "image/webp"

		bytes.size >= 8 &&
			bytes[0] == 0x89.toByte() &&
			bytes[1] == 'P'.code.toByte() &&
			bytes[2] == 'N'.code.toByte() &&
			bytes[3] == 'G'.code.toByte() -> "image/png"

		bytes.size >= 3 &&
			bytes[0] == 0xFF.toByte() &&
			bytes[1] == 0xD8.toByte() &&
			bytes[2] == 0xFF.toByte() -> "image/jpeg"

		bytes.size >= 6 &&
			bytes[0] == 'G'.code.toByte() &&
			bytes[1] == 'I'.code.toByte() &&
			bytes[2] == 'F'.code.toByte() &&
			bytes[3] == '8'.code.toByte() -> "image/gif"

		bytes.size >= 12 &&
			bytes[4] == 'f'.code.toByte() &&
			bytes[5] == 't'.code.toByte() &&
			bytes[6] == 'y'.code.toByte() &&
			bytes[7] == 'p'.code.toByte() -> "image/avif"

		else -> null
	}

	private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
		val mac = Mac.getInstance("HmacSHA256")
		mac.init(SecretKeySpec(key, "HmacSHA256"))
		return mac.doFinal(msg)
	}

	private fun leadingZeroBits(hash: ByteArray): Int {
		var zeros = 0
		for (b in hash) {
			val unsigned = b.toInt() and 0xFF
			if (unsigned == 0) {
				zeros += 8
			} else {
				zeros += Integer.numberOfLeadingZeros(unsigned) - 24
				break
			}
		}
		return zeros
	}

	private fun BigInteger.toUnsignedFixedBytes(size: Int): ByteArray {
		val raw = toByteArray()
		val out = ByteArray(size)
		if (raw.size == size) return raw
		if (raw.size > size) {
			System.arraycopy(raw, raw.size - size, out, 0, size)
		} else {
			System.arraycopy(raw, 0, out, size - raw.size, raw.size)
		}
		return out
	}

	private fun readVarUInt32(buf: ByteArray, start: Int): Pair<Int, Int>? {
		var value = 0
		var shift = 0
		var pos = start
		while (pos < buf.size) {
			val b = buf[pos++].toInt() and 0xFF
			value = value or ((b and 0x7F) shl shift)
			if ((b and 0x80) == 0) {
				return value to pos
			}
			shift += 7
			if (shift >= 35) return null
		}
		return null
	}

	private fun hexToBytes(hex: String): ByteArray {
		require(hex.length % 2 == 0)
		return ByteArray(hex.length / 2) { i ->
			hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
		}
	}
}
