package com.mina.legadostudio.runtime

import com.google.gson.Gson
import com.mina.legadostudio.domain.BookSourceValidator
import com.mina.legadostudio.network.HttpFetcher
import io.legado.app.model.analyzeRule.LegadoRuleEngine
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64

class SandboxStrengthenTest {
    private fun newEvaluator(fetcher: HttpFetcher = HttpFetcher()): RhinoEvaluator =
        RhinoEvaluator(fetcher, Gson())

    @Test
    fun sourceLoginHeaderAndRemoveInfoWorkAcrossCalls() {
        val evaluator = newEvaluator()
        val anchor = "https://sandbox-login-header.example/source"
        val bindings = mapOf(RhinoEvaluator.BINDING_SOURCE_ANCHOR to anchor)

        val setJsonRes = evaluator.evaluate(
            """
            source.putLoginInfo('{"token":"tok-1"}');
            source.putLoginHeader('{"Authorization":"Bearer abc","X-Token":"123"}');
            var hStr = source.getLoginHeader();
            var hMap1 = source.getLoginHeaderMap();
            var authBeforeReplace = hMap1.get("Authorization");
            source.putLoginHeader({"X-Extra":"456"});
            var hMap2 = source.getLoginHeaderMap();
            JSON.stringify({
              hStr: hStr,
              auth: authBeforeReplace,
              replacedAuth: hMap2.get("Authorization"),
              extra: hMap2.get("X-Extra"),
              token: source.getLoginInfo("token")
            });
            """.trimIndent(),
            baseUrl = anchor,
            bindings = bindings,
        )
        assertTrue(setJsonRes.value!!.contains("Bearer abc"))
        assertTrue(setJsonRes.value!!.contains("\"replacedAuth\":null"))
        assertTrue(setJsonRes.value!!.contains("456"))
        assertTrue(setJsonRes.value!!.contains("tok-1"))

        val removed = evaluator.evaluate(
            """
            source.removeLoginHeader();
            source.removeLoginInfo();
            JSON.stringify({ header: source.getLoginHeader(), headerMap: source.getLoginHeaderMap(), info: source.getLoginInfo() });
            """.trimIndent(),
            baseUrl = anchor,
            bindings = bindings,
        )
        assertTrue(removed.value!!.contains("\"header\":null"))
        assertTrue(removed.value!!.contains("\"headerMap\":null"))
        assertTrue(removed.value!!.contains("\"info\":null"))
    }

    @Test
    fun cookieHelpersWorkWithoutContext() {
        val evaluator = newEvaluator()
        val res = evaluator.evaluate(
            """
            var parsed = cookie.cookieToMap("a=1; b=hello%3Dworld; c=3");
            var rebuilt = cookie.mapToCookie({ x: "10", y: "20" });
            var merged = cookie.mergeCookies("a=1; b=2", "b=override; c=3");
            JSON.stringify({ b: parsed.get("b"), rebuilt: rebuilt, merged: merged });
            """.trimIndent(),
        )
        val body = res.value!!
        assertTrue(body.contains("hello%3Dworld"))
        assertTrue(body.contains("x=10; y=20"))
        assertTrue(body.contains("a=1; b=override; c=3"))
    }

    @Test
    fun cacheFileAndTypedGettersWorkAndSnapshotWrites() {
        val evaluator = newEvaluator()
        val snap = SnapshottingCache()
        val res = evaluator.evaluate(
            """
            cache.putFile("sign.js", "function sign(){return 1;}");
            cache.put("nInt", "42");
            cache.put("nLong", "9000000000");
            cache.put("nDouble", "3.14159");
            cache.put("nFloat", "2.5");
            JSON.stringify({
              file: cache.getFile("sign.js"),
              i: cache.getInt("nInt"),
              l: cache.getLong("nLong"),
              d: cache.getDouble("nDouble"),
              f: cache.getFloat("nFloat")
            });
            """.trimIndent(),
            bindings = mapOf("cache" to snap),
        )
        val body = res.value!!
        assertTrue(body.contains("function sign(){return 1;}"))
        assertTrue(body.contains("\"i\":42"))
        assertTrue(body.contains("\"l\":9000000000"))
        assertTrue(body.contains("3.14159"))
        assertTrue(body.contains("2.5"))
        assertEquals("function sign(){return 1;}", snap.getFile("sign.js"))
        assertEquals(42, snap.getInt("nInt"))
        assertEquals(9000000000L, snap.getLong("nLong"))
        assertNull(snap.getInt("missing"))
        assertTrue(snap.recentPuts().any { it.contains("putFile sign.js") })
    }

    @Test
    fun byteArrayAndFlagsOverloadsWork() {
        val evaluator = newEvaluator()
        val rawBytes = "hello-bytes".toByteArray(Charsets.UTF_8)
        val keyBytes = "secret-key".toByteArray(Charsets.UTF_8)
        val res = evaluator.evaluate(
            """
            var b64FromBytes = java.base64Encode(rawBytes);
            var b64NoWrap = java.base64Encode("hello-flags", 2);
            var hex = java.hexEncodeToString(rawBytes);
            var shaHex = java.digestHex(rawBytes, "SHA-256");
            var hmacHex = java.HMacHex(rawBytes, "HmacSHA256", keyBytes);
            JSON.stringify({ b64FromBytes: b64FromBytes, b64NoWrap: b64NoWrap, hex: hex, shaHex: shaHex, hmacHex: hmacHex });
            """.trimIndent(),
            bindings = mapOf("rawBytes" to rawBytes, "hmacKey" to keyBytes, "keyBytes" to keyBytes),
        )
        val expectedB64 = Base64.getEncoder().encodeToString(rawBytes)
        val expectedFlags = Base64.getEncoder().encodeToString("hello-flags".toByteArray(Charsets.UTF_8))
        val expectedHex = rawBytes.joinToString("") { "%02x".format(it) }
        val json = Gson().fromJson(res.value, Map::class.java)
        assertEquals(expectedB64, json["b64FromBytes"])
        assertEquals(expectedFlags, json["b64NoWrap"])
        assertEquals(expectedHex, json["hex"])
        assertEquals(64, (json["shaHex"] as String).length)
        assertEquals(64, (json["hmacHex"] as String).length)
    }

    @Test
    fun symmetricConvenienceWrappersRoundTrip() {
        val evaluator = newEvaluator()
        val res = evaluator.evaluate(
            """
            var aesKey = "1234567890abcdef";
            var aesIv = "fedcba0987654321";
            var aesCipher = java.aesEncodeToBase64String("plain-aes", aesKey, "AES/CBC/PKCS5Padding", aesIv);
            var aesPlain1 = java.aesBase64DecodeToString(aesCipher, aesKey, "AES/CBC/PKCS5Padding", aesIv);
            var aesPlain2 = java.aesDecodeArgsBase64Str(aesCipher, java.base64Encode(aesKey), "AES/CBC/PKCS5Padding", java.base64Encode(aesIv));

            var desKey = "12345678";
            var desIv = "87654321";
            var desCipher = java.desEncodeToBase64String("plain-des", desKey, "DES/CBC/PKCS5Padding", desIv);
            var desPlain = java.desBase64DecodeToString(desCipher, desKey, "DES/CBC/PKCS5Padding", desIv);

            var tdesKey = "1234567890abcdef12345678";
            var tdesCipher = java.tripleDESEncodeStr("plain-3des", tdesKey, "CBC", "PKCS5Padding", desIv);
            var tdesPlain = java.tripleDESDecodeStr(tdesCipher, tdesKey, "CBC", "PKCS5Padding", desIv);

            JSON.stringify({ aes1: aesPlain1, aes2: aesPlain2, des: desPlain, tdes: tdesPlain });
            """.trimIndent(),
        )
        val json = Gson().fromJson(res.value, Map::class.java)
        assertEquals("plain-aes", json["aes1"])
        assertEquals("plain-aes", json["aes2"])
        assertEquals("plain-des", json["des"])
        assertEquals("plain-3des", json["tdes"])
    }

    @Test
    fun asymmetricCryptoAndSignWork() {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val privB64 = Base64.getEncoder().encodeToString(keyPair.private.encoded)
        val evaluator = newEvaluator()
        val res = evaluator.evaluate(
            """
            var rsa = java.createAsymmetricCrypto("RSA/ECB/PKCS1Padding");
            rsa.setPublicKey(pubB64);
            rsa.setPrivateKey(privB64);
            var encB64 = rsa.encryptBase64("rsa-secret");
            var encHex = rsa.encryptHex("rsa-hex");
            var dec = rsa.decryptBase64Str(encB64);

            var signer = java.createSign("SHA256withRSA");
            signer.setPrivateKey(privB64);
            signer.setPublicKey(pubB64);
            var sigB64 = signer.signBase64("payload-123");
            var sigHex = signer.signHex("payload-123");
            var verified = signer.verify("payload-123", sigB64);

            JSON.stringify({ dec: dec, encHexLen: String(encHex).length, sigHexLen: String(sigHex).length, verified: verified });
            """.trimIndent(),
            bindings = mapOf("pubB64" to pubB64, "privB64" to privB64),
        )
        val json = Gson().fromJson(res.value, Map::class.java)
        assertEquals("rsa-secret", json["dec"])
        assertEquals(true, json["verified"])
        assertTrue((json["encHexLen"] as Number).toInt() > 128)
        assertTrue((json["sigHexLen"] as Number).toInt() > 128)
    }

    @Test
    fun chapterNumberingAndDeviceStubsWork() {
        val evaluator = newEvaluator()
        val res = evaluator.evaluate(
            """
            var ch = java.toNumChapter("第十二章 楔子，第一百零五回");
            var aid = java.androidId();
            var did = java.deviceID();
            JSON.stringify({ ch: ch, aid: aid, did: did });
            """.trimIndent(),
        )
        val json = Gson().fromJson(res.value, Map::class.java)
        assertEquals("第12章 楔子，第105回", json["ch"])
        assertEquals("sandbox-android-id", json["aid"])
        assertEquals("sandbox-device-id", json["did"])
        assertTrue(res.logs.any { it.contains("androidId") || it.contains("deviceID") })
    }

    @Test
    fun cacheFileImportScriptAndRemoteJsLibWorkWithMockWebServer() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("cached-file-payload"))
            server.enqueue(MockResponse().setBody("var fromImport = 'ok-import';"))
            server.enqueue(MockResponse().setBody("function remoteSign(v) { return 'sig:' + v; }"))
            server.start()

            val cacheUrl = server.url("/static/dict.txt").toString()
            val importUrl = server.url("/scripts/helper.js").toString()
            val remoteLibUrl = server.url("/libs/sign.js").toString()

            val fetcher = HttpFetcher()
            val rhino = newEvaluator(fetcher)
            val sharedCache = CacheJsApi()

            val cachedRes = rhino.evaluate(
                """
                var first = java.cacheFile(cacheUrl, 60);
                var second = java.cacheFile(cacheUrl, 60);
                var imported = java.importScript(importUrl);
                JSON.stringify({ first: first, second: second, imported: imported });
                """.trimIndent(),
                bindings = mapOf("cacheUrl" to cacheUrl, "importUrl" to importUrl, "cache" to sharedCache),
            )
            val json = Gson().fromJson(cachedRes.value, Map::class.java)
            assertEquals("cached-file-payload", json["first"])
            assertEquals("cached-file-payload", json["second"])
            assertEquals("var fromImport = 'ok-import';", json["imported"])
            assertEquals(2, server.requestCount)

            val gapError = runCatching {
                rhino.evaluate("""java.importScript("local.js");""")
            }.exceptionOrNull()
            assertTrue(gapError != null)
            assertTrue(gapError!!.message!!.contains("[sandbox_capability_gap:importScript]"))

            val runtime = EmbeddedLegadoRuntime(fetcher, BookSourceValidator(), LegadoRuleEngine(), rhino)
            val inlineEval = runtime.evaluate(
                js = "inlineAdd(20, 22)",
                baseUrl = server.url("/").toString(),
                previous = null,
                origin = null,
                jsLib = "function inlineAdd(a, b) { return a + b; }",
            )
            assertEquals("42.0", inlineEval.value)

            val remoteEval = runtime.evaluate(
                js = "remoteSign('abc')",
                baseUrl = server.url("/").toString(),
                previous = null,
                origin = null,
                jsLib = """{"sign":"$remoteLibUrl"}""",
            )
            assertEquals("sig:abc", remoteEval.value)
            assertEquals(3, server.requestCount)

            val badRemoteUrl = server.url("/missing.js").toString()
            server.enqueue(MockResponse().setResponseCode(500).setBody("err"))
            val remoteErr = runCatching {
                runtime.evaluate(
                    js = "'should-fail-loud'",
                    baseUrl = server.url("/").toString(),
                    previous = null,
                    origin = null,
                    jsLib = """{"missing":"$badRemoteUrl"}""",
                )
            }.exceptionOrNull()
            assertTrue(remoteErr is ReaderRuntimeEnvironmentException)
            assertEquals("remote_js_lib", (remoteErr as ReaderRuntimeEnvironmentException).capability)
            assertTrue(remoteErr.message!!.contains("HTTP 500"))
        }
    }
}
