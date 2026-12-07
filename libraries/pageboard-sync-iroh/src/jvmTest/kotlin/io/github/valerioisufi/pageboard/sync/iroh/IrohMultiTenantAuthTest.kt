package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.PutResult
import io.github.valerioisufi.pageboard.sync.SyncTokenProvider
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import java.nio.file.Files
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSyncApi::class)
class IrohMultiTenantAuthTest {

    private fun hs256Jwt(secret: ByteArray, subject: String, audience: String, expEpochSecs: Long, maxBytes: Long? = null): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray())
        val payloadJson = if (maxBytes != null) {
            """{"sub":"$subject","aud":"$audience","exp":$expEpochSecs,"max_bytes":$maxBytes}"""
        } else {
            """{"sub":"$subject","aud":"$audience","exp":$expEpochSecs}"""
        }
        val payload = encoder.encodeToString(payloadJson.encodeToByteArray())
        val signingInput = "$header.$payload"
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        val sig = encoder.encodeToString(mac.doFinal(signingInput.encodeToByteArray()))
        return "$signingInput.$sig"
    }

    @Test
    fun relayAndMailboxStoreAuthenticatePerUserJwtsAndEnforceQuotas() {
        val jwtSecret = "multi-tenant-shared-hmac-secret".encodeToByteArray()
        val storeRelayToken = "mailbox-server-relay-token"
        val relayBinary = assertNotNull(System.getProperty("pageboard.iroh.devRelay"))
        val storeBinary = assertNotNull(System.getProperty("pageboard.iroh.mailboxStore"))

        val relayProcess = ProcessBuilder(
            relayBinary,
            "0",
            "--jwt-secret",
            jwtSecret.decodeToString(),
            storeRelayToken
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

        val tempDir = Files.createTempDirectory("pb-multitenant-store")
        var storeProcess: Process? = null
        try {
            val relayUrl = assertNotNull(relayProcess.inputStream.bufferedReader().readLine())
            val secretFile = tempDir.resolve("jwt.secret")
            val relayTokenFile = tempDir.resolve("relay.token")
            Files.write(secretFile, jwtSecret)
            Files.writeString(relayTokenFile, storeRelayToken)

            storeProcess = ProcessBuilder(
                storeBinary,
                "--data", tempDir.resolve("data").toString(),
                "--relay", relayUrl,
                "--jwt-secret-file", secretFile.toString(),
                "--relay-token-file", relayTokenFile.toString(),
                "--default-tenant-bytes", "1500"
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val storeAddress = assertNotNull(storeProcess.inputStream.bufferedReader().readLine())
            val storeId = storeAddress.substringBefore(' ')

            irohSyncTest { scope ->
                val exp = System.currentTimeMillis() / 1000L + 300L
                val requestedAudiences = mutableListOf<String>()
                val aliceProvider = SyncTokenProvider { aud ->
                    requestedAudiences += aud
                    hs256Jwt(jwtSecret, "user-alice", aud, exp)
                }

                val aliceStore = IrohMailboxStore(
                    scope = scope,
                    relays = RelayConfig(listOf(relayUrl), store = storeId),
                    connectTimeoutMs = 15_000L,
                    tokenProvider = aliceProvider
                )
                val cap = ByteArray(32) { 0x42 }
                val firstSession = aliceStore.open()
                try {
                    assertTrue(SyncTokenProvider.AUDIENCE_RELAY in requestedAudiences)
                    assertTrue(SyncTokenProvider.AUDIENCE_MAILBOX in requestedAudiences)
                    val record = ByteArray(1100) { 1 }
                    val stored = firstSession.put(cap, null, listOf(record))
                    assertTrue(stored is PutResult.Stored)

                    val fetched = firstSession.fetch(cap, 0L, 1 shl 20)
                    assertEquals(1, fetched.records.size)
                    assertContentEquals(record, fetched.records.single().bytes)

                    // Second write pushes user-alice over the 1500-byte tenant quota
                    assertTrue(firstSession.put(ByteArray(32) { 0x43 }, null, listOf(ByteArray(1100) { 2 })) is PutResult.Refused)
                } finally {
                    firstSession.close()
                }

                // A second tenant has an independent quota
                val bobStore = IrohMailboxStore(
                    scope = scope,
                    relays = RelayConfig(listOf(relayUrl), store = storeId),
                    connectTimeoutMs = 15_000L,
                    tokenProvider = SyncTokenProvider { aud -> hs256Jwt(jwtSecret, "user-bob", aud, exp) }
                )
                val bobSession = bobStore.open()
                try {
                    assertTrue(bobSession.put(ByteArray(32) { 0x44 }, null, listOf(ByteArray(1100) { 3 })) is PutResult.Stored)
                } finally {
                    bobSession.close()
                }

                // Invalid / expired JWT is refused
                val badStore = IrohMailboxStore(
                    scope = scope,
                    relays = RelayConfig(listOf(relayUrl), store = storeId),
                    connectTimeoutMs = 3_000L,
                    tokenProvider = SyncTokenProvider { "not.a.jwt" }
                )
                assertFailsWith<SyncException> { badStore.open() }
            }
        } finally {
            storeProcess?.outputStream?.close()
            storeProcess?.destroy()
            relayProcess.outputStream.close()
            relayProcess.destroy()
            tempDir.toFile().deleteRecursively()
        }
    }
}
