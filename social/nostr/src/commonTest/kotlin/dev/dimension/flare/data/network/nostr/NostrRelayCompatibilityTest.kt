package dev.dimension.flare.data.network.nostr

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl as QuartzNormalizedRelayUrl

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NostrRelayCompatibilityTest {
    @Test
    fun replaceableListsStillCollectNewerVersionsFromSlowerRelays() =
        runTest {
            QuartzTestRelays(this).use { network ->
                network.silentRelays = setOf(network.relays.last())
                val old = nostrTestEvent(kind = 3, time = 1)
                val newer = nostrTestEvent(kind = 3, time = 2, tags = listOf(listOf("p", nostrTestSigner(1).pubKey)))
                network.storedEvents += old
                backgroundScope.launch {
                    delay(2_500)
                    network.deliver(newer)
                }
                val events = network.client.fetchNostrEvents(network.relays, listOf(Filter(kinds = listOf(3), limit = 1)))
                assertEquals(newer.id, events.first().id)
                assertEquals(0, network.client.registrySizes().liveRequests)
            }
        }

    @Test
    fun silentRelayDoesNotHoldHealthyResultsForAMinute() =
        runTest {
            QuartzTestRelays(this).use { network ->
                network.silentRelays = setOf(network.relays.last())
                val event = nostrTestEvent()
                network.storedEvents += event
                backgroundScope.launch {
                    while (true) {
                        delay(500)
                        network.deliver(event)
                    }
                }
                val start = testScheduler.currentTime
                assertEquals(
                    listOf(event.id),
                    network.client.fetchNostrEvents(network.relays, listOf(Filter(kinds = listOf(1)))).map { it.id },
                )
                assertTrue(
                    testScheduler.currentTime - start < 5_000,
                    "A silent relay held the completed results for ${testScheduler.currentTime - start} ms",
                )
                assertEquals(0, network.client.registrySizes().liveRequests)
            }
        }

    @Test
    fun firstQueryDoesNotCancelAHandshakeStillInProgress() =
        runTest {
            var handshakes = 0
            var cancelled = 0
            val engine =
                MockEngine(
                    MockEngineConfig().apply {
                        dispatcher = StandardTestDispatcher(testScheduler)
                        addHandler {
                            handshakes++
                            try {
                                // A TLS/WebSocket handshake which takes longer than 200 ms.
                                awaitCancellation()
                            } finally {
                                cancelled++
                            }
                        }
                    },
                )
            HttpClient(engine) { install(WebSockets) }.use { http ->
                val client =
                    DefaultFlareNostrClient(
                        websocketFactory =
                            RelayWebSocketFactory { url, out ->
                                NostrWebSocket(url, http, out, backgroundScope)
                            },
                        parentScope = backgroundScope,
                    )
                try {
                    val relay = QuartzNormalizedRelayUrl("wss://relay.example/")
                    client.subscribe(
                        "slow-handshake",
                        mapOf(relay to listOf(Filter(kinds = listOf(1)))),
                        object : NostrSubscriptionListener {
                            override suspend fun onEvent(
                                event: SignedNostrEvent,
                                relay: QuartzNormalizedRelayUrl,
                            ) = Unit
                        },
                    )
                    runCurrent()
                    advanceTimeBy(250)
                    runCurrent()
                    assertEquals(1, handshakes, "A pending handshake must not be restarted by the subscription's reconnect pass")
                    assertEquals(0, cancelled)
                } finally {
                    client.close()
                }
            }
            engine.close()
        }

    @Test
    fun publicationWaitsForNip42AuthenticationAndFinalAcknowledgement() =
        runTest {
            QuartzTestRelays(backgroundScope).use { network ->
                network.requireAuthentication = true
                network.acceptedRelays = network.relays.take(3).toSet()
                val auth = network.client.authenticateNostrRelays(backgroundScope, delayedSigner()) { network.relays }
                try {
                    val event = nostrTestEvent()
                    assertEquals(event.id, network.client.publishNostrEvent(event, network.relays))
                    assertEquals(network.acceptedRelays, network.acceptedPublications.map { it.first }.toSet())
                    assertEquals(setOf(event.id), network.acceptedPublications.map { it.second.id }.toSet())
                } finally {
                    auth.destroy()
                }
            }
        }

    @Test
    fun failedAuthenticationAndInsufficientPostAuthAcknowledgementsStillFail() =
        runTest {
            for (acceptAuth in listOf(false, true)) {
                QuartzTestRelays(backgroundScope).use { network ->
                    network.requireAuthentication = true
                    network.acceptAuthentication = acceptAuth
                    network.acceptedRelays = network.relays.take(2).toSet()
                    val auth = network.client.authenticateNostrRelays(backgroundScope, delayedSigner()) { network.relays }
                    try {
                        assertFailsWith<IllegalStateException> {
                            network.client.publishNostrEvent(nostrTestEvent(), network.relays)
                        }
                        assertEquals(
                            if (acceptAuth) 2 else 0,
                            network.acceptedPublications
                                .map { it.first }
                                .toSet()
                                .size,
                        )
                    } finally {
                        auth.destroy()
                    }
                }
            }
        }

    @Test
    fun publicationStopsWaitingWhenCancelledDuringAuthentication() =
        runTest {
            QuartzTestRelays(backgroundScope).use { network ->
                network.requireAuthentication = true
                val auth = network.client.authenticateNostrRelays(backgroundScope, delayedSigner()) { network.relays }
                try {
                    val event = nostrTestEvent()
                    val pending = async { network.client.publishNostrEvent(event, network.relays) }
                    runCurrent()
                    advanceTimeBy(100)
                    runCurrent()
                    assertFalse(pending.isCompleted)
                    pending.cancelAndJoin()
                    assertTrue(pending.isCancelled)
                } finally {
                    auth.destroy()
                }
            }
        }

    @Test
    fun declinedAuthBeforeClosedReturnsPromptlyWithoutWaitingFifteenSeconds() =
        runTest {
            QuartzTestRelays(backgroundScope).use { network ->
                network.requireAuthentication = true
                val interactiveOnlySigner =
                    object : NostrEventSigner {
                        override val canSign = true
                        override val canSignWithoutInteraction = false

                        override suspend fun sign(template: NostrEventTemplate): SignedNostrEvent = error("Must not prompt")
                    }
                val auth = network.client.authenticateNostrRelays(backgroundScope, interactiveOnlySigner) { network.relays }
                try {
                    val start = testScheduler.currentTime
                    val result = network.client.fetchNostrEventsResult(network.relays, listOf(Filter(kinds = listOf(1))))
                    val elapsed = testScheduler.currentTime - start
                    assertFalse(result.anyRelayServed)
                    assertTrue(result.detail?.contains("auth-required:") == true, "Expected auth-required detail, got ${result.detail}")
                    assertTrue(elapsed < 2_000, "Declined auth stalled fetch for $elapsed ms")
                } finally {
                    auth.destroy()
                }
            }
        }

    @Test
    fun rejectedAuthBeforePublishAuthRequiredFailsPromptly() =
        runTest {
            QuartzTestRelays(backgroundScope).use { network ->
                network.requireAuthentication = true
                network.acceptAuthentication = false
                val immediateSigner =
                    object : NostrEventSigner {
                        override val canSign = true
                        override val canSignWithoutInteraction = true

                        override suspend fun sign(template: NostrEventTemplate): SignedNostrEvent = nostrTestSigner().sign(template)
                    }
                val auth = network.client.authenticateNostrRelays(backgroundScope, immediateSigner) { network.relays }
                try {
                    val start = testScheduler.currentTime
                    assertFailsWith<IllegalStateException> {
                        network.client.publishNostrEvent(nostrTestEvent(), network.relays)
                    }
                    val elapsed = testScheduler.currentTime - start
                    assertTrue(elapsed < 2_000, "Rejected auth stalled publish for $elapsed ms")
                } finally {
                    auth.destroy()
                }
            }
        }

    @Test
    fun declinedAuthOnAlreadyConnectedRelayFailsPromptlyOnSecondPublish() =
        runTest {
            QuartzTestRelays(backgroundScope).use { network ->
                network.requireAuthentication = true
                val interactiveOnlySigner =
                    object : NostrEventSigner {
                        override val canSign = true
                        override val canSignWithoutInteraction = false

                        override suspend fun sign(template: NostrEventTemplate): SignedNostrEvent = error("Must not prompt")
                    }
                val auth = network.client.authenticateNostrRelays(backgroundScope, interactiveOnlySigner) { network.relays }
                try {
                    assertFailsWith<IllegalStateException> {
                        network.client.publishNostrEvent(nostrTestEvent("first"), network.relays)
                    }
                    val start = testScheduler.currentTime
                    assertFailsWith<IllegalStateException> {
                        network.client.publishNostrEvent(nostrTestEvent("second"), network.relays)
                    }
                    val elapsed = testScheduler.currentTime - start
                    assertTrue(elapsed < 2_000, "Second publish after declined auth stalled for $elapsed ms")
                } finally {
                    auth.destroy()
                }
            }
        }

    private fun delayedSigner() =
        object : NostrEventSigner {
            override val canSign = true
            override val canSignWithoutInteraction = true

            override suspend fun sign(template: NostrEventTemplate): SignedNostrEvent {
                delay(1_000)
                return nostrTestSigner().sign(template)
            }
        }
}
