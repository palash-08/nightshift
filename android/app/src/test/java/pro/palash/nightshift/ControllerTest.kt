package pro.palash.nightshift

import okhttp3.Credentials
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ControllerTest {
    private lateinit var server: MockWebServer
    private lateinit var controller: Controller

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        controller = Controller(origin(), "")
    }

    @After
    fun stop() {
        controller.close()
        server.shutdown()
    }

    @Test
    fun acceptsHttpsAndLocalHttpOrigins() {
        Controller.originOf("https://nightshift.example")
        Controller.originOf("https://nightshift.example/")
        Controller.originOf("http://localhost:8000")
        Controller.originOf("http://127.0.0.1:8000")
        Controller.originOf("http://10.0.2.2:8000")
    }

    @Test
    fun rejectsUnsafeOrigins() {
        listOf(
            "http://nightshift.example",
            "https://user:pass@nightshift.example",
            "https://nightshift.example?x=1",
            "https://nightshift.example/api",
            "ftp://localhost",
            "https://nightshift.example#frag",
        ).forEach { url ->
            try {
                Controller(url, "")
                fail("accepted $url")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun stateParsesSandboxSnapshot() {
        server.enqueue(MockResponse().setBody(sandboxJson()))
        val room = controller.state()
        assertEquals("rev-1", room.revision)
        assertEquals("standby", room.phase)
        assertFalse(room.live)
        assertEquals("Nginx", room.services[0].name)
        assertEquals("healthy", room.services[0].status)
        assertNull(room.pending)
        assertEquals("Nightshift", room.transcript[0].speaker)
        assertFalse(room.monitor)
        assertNull(room.triage)
        assertNull(room.repair)
        assertNull(room.decision)
        assertTrue(room.audit.isEmpty())
        assertNull(room.policy)
        val recorded = server.takeRequest()
        assertEquals("/api/state", recorded.path)
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun stateParsesMonitorSnapshotAndSendsBasicAuth() {
        controller.close()
        controller = Controller(origin(), "operator-password")
        server.enqueue(MockResponse().setBody(monitorJson()))
        val room = controller.state()
        assertTrue(room.monitor)
        assertEquals("assisted", room.policy)
        assertNull(room.decision)
        assertTrue(room.audit.isEmpty())
        assertEquals("Probe", room.triage)
        assertEquals("Restart worker", room.repair)
        assertEquals("approve-1", room.pending?.id)
        assertEquals("Restart worker", room.pending?.label)
        assertEquals(1_700_000_045.0, room.pending?.expires)
        assertEquals(
            Credentials.basic("nightshift", "operator-password"),
            server.takeRequest().getHeader("Authorization"),
        )
    }

    @Test
    fun eventPostsRevisionApprovalAndValue() {
        server.enqueue(MockResponse().setBody(monitorJson()))
        val current = controller.state()
        server.takeRequest()
        server.enqueue(MockResponse().setBody(sandboxJson(phase = "recovered")))
        val next = controller.event(current, "approve")
        assertEquals("recovered", next.phase)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/events", recorded.path)
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("rev-2", body.getString("revision"))
        assertEquals("approve", body.getString("kind"))
        assertEquals("", body.getString("value"))
        assertEquals("approve-1", body.getString("approval"))
    }

    @Test
    fun eventPostsNullApprovalAndSayValue() {
        server.enqueue(MockResponse().setBody(sandboxJson(phase = "active", repair = "Restart Nginx")))
        val current = controller.state()
        server.takeRequest()
        server.enqueue(MockResponse().setBody(sandboxJson(phase = "active", repair = "Restart Nginx")))
        val next = controller.event(current, "say", "check status")
        assertEquals("Restart Nginx", next.repair)
        val recorded = server.takeRequest()
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("rev-1", body.getString("revision"))
        assertEquals("say", body.getString("kind"))
        assertEquals("check status", body.getString("value"))
        assertTrue(body.isNull("approval"))
    }

    @Test
    fun transcribePostsMp4AndReturnsText() {
        server.enqueue(MockResponse().setBody("""{"text":"check status"}"""))
        assertEquals("check status", controller.transcribe(byteArrayOf(1, 2, 3)))
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/transcribe", recorded.path)
        assertEquals("audio/mp4", recorded.getHeader("Content-Type"))
        assertArrayEquals(byteArrayOf(1, 2, 3), recorded.body.readByteArray())
    }

    @Test
    fun speechReturnsWavBytes() {
        server.enqueue(MockResponse().setBody("RIFF").setHeader("Content-Type", "audio/wav"))
        assertArrayEquals("RIFF".toByteArray(), controller.speech("line-1"))
        assertEquals("/api/speech/line-1", server.takeRequest().path)
    }

    @Test
    fun redirectsAreNotFollowed() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", origin() + "/api/state"),
        )
        try {
            controller.state()
            fail("followed redirect")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("302"))
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun writesAreNotRetried() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        try {
            controller.transcribe(byteArrayOf(9))
            fail("retry hid disconnect")
        } catch (_: IOException) {
        }
        assertEquals(1, server.requestCount)

        server.enqueue(MockResponse().setBody(sandboxJson(phase = "active")))
        val current = controller.state()
        server.takeRequest()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        try {
            controller.event(current, "approve")
            fail("retry hid event disconnect")
        } catch (_: IOException) {
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun writesAreNotReplayedAfterRetryAfter() {
        server.enqueue(MockResponse().setBody(sandboxJson(phase = "active")))
        val current = controller.state()
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody(sandboxJson(phase = "recovered")))
        try {
            controller.event(current, "approve")
            fail("replay hid 503")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("503"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun httpErrorsThrow() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("Incident changed."))
        try {
            controller.state()
            fail("accepted 409")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("409"))
        }
    }

    @Test
    fun closeCancelsOutstandingCalls() {
        server.enqueue(
            MockResponse()
                .setBody(sandboxJson())
                .setBodyDelay(5, TimeUnit.SECONDS),
        )
        var failed = false
        val worker =
            thread {
                try {
                    controller.state()
                } catch (_: IOException) {
                    failed = true
                }
            }
        Thread.sleep(150)
        controller.close()
        worker.join(2_000)
        assertTrue(failed)
        try {
            controller.state()
            fail("call after close")
        } catch (_: IOException) {
        }
    }

    @Test
    fun parsesMonitorDecisionAuditAndPolicy() {
        val raw =
            """
            {
              "revision": "rev-3",
              "phase": "verifying",
              "scenario": "worker_down",
              "live": true,
              "monitor": {
                "policy": "autonomous",
                "online": true,
                "detail": "unreachable",
                "managed": true,
                "failures": 2,
                "successes": 0,
                "attempted": false
              },
              "services": [{"id":"worker","name":"Demo worker","status":"critical","detail":"unreachable"}],
              "pending": null,
              "decision": {
                "tier": "confirm",
                "action": "restart_worker",
                "source": "Prism",
                "probabilities": {"safe": 0.05, "confirm": 0.9, "block": 0}
              },
              "transcript": [{"id":"line-3","speaker":"Nightshift","text":"Restarting worker."}],
              "audit": [
                {"at": 1700000046123, "message": "Policy pre-authorized one restart", "tier": "confirm"},
                {"message": "Prism · Restart worker", "tier": "confirm", "at": 1700000045000}
              ],
              "triage": "DeepSeek V4.1 Flash",
              "repair": "Restart worker"
            }
            """.trimIndent()
        val room = Controller.parseRoom(raw)
        assertTrue(room.monitor)
        assertEquals("autonomous", room.policy)
        assertEquals(
            Decision(
                tier = "confirm",
                source = "Prism",
                probabilities = mapOf("safe" to 0.05, "confirm" to 0.9, "block" to 0.0),
            ),
            room.decision,
        )
        assertEquals(
            listOf(
                AuditEntry(
                    message = "Policy pre-authorized one restart",
                    tier = "confirm",
                    at = 1_700_000_046_123L,
                ),
                AuditEntry(
                    message = "Prism · Restart worker",
                    tier = "confirm",
                    at = 1_700_000_045_000L,
                ),
            ),
            room.audit,
        )
    }

    @Test
    fun parsesDecisionWithoutFabricatingProbabilities() {
        val localDecision =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-4",
                  "phase": "active",
                  "live": false,
                  "services": [],
                  "pending": null,
                  "decision": {"tier": "safe", "action": "inspect", "source": "Local rules", "probabilities": null},
                  "transcript": [],
                  "audit": [],
                  "triage": "Sandbox",
                  "repair": "Restart Nginx"
                }
                """.trimIndent(),
            )
        assertEquals(Decision("safe", "Local rules", emptyMap()), localDecision.decision)

        val partialProbabilities =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-5",
                  "phase": "active",
                  "live": true,
                  "services": [],
                  "pending": null,
                  "decision": {"tier": "block", "action": null, "source": "Prism", "probabilities": {"block": 0.92}},
                  "transcript": [],
                  "audit": [],
                  "triage": "Sarvam 105B",
                  "repair": "Restart Nginx"
                }
                """.trimIndent(),
            )
        assertEquals(Decision("block", "Prism", mapOf("block" to 0.92)), partialProbabilities.decision)

        val omittedProbabilities =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-6",
                  "phase": "active",
                  "live": true,
                  "services": [],
                  "pending": null,
                  "decision": {"tier": "block", "action": null, "source": "Prism unavailable"},
                  "transcript": [],
                  "audit": [],
                  "triage": "Sandbox fallback",
                  "repair": "Restart Nginx"
                }
                """.trimIndent(),
            )
        assertEquals(Decision("block", "Prism unavailable", emptyMap()), omittedProbabilities.decision)
    }

    @Test
    fun handlesNullMissingAndMalformedDecisionAuditAndPolicy() {
        val absent =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-7",
                  "phase": "standby",
                  "live": false,
                  "services": [],
                  "transcript": []
                }
                """.trimIndent(),
            )
        assertNull(absent.decision)
        assertTrue(absent.audit.isEmpty())
        assertFalse(absent.monitor)
        assertNull(absent.policy)

        val explicitNulls =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-8",
                  "phase": "standby",
                  "live": false,
                  "monitor": null,
                  "services": [],
                  "pending": null,
                  "decision": null,
                  "transcript": [],
                  "audit": null,
                  "triage": null,
                  "repair": null
                }
                """.trimIndent(),
            )
        assertNull(explicitNulls.decision)
        assertTrue(explicitNulls.audit.isEmpty())
        assertFalse(explicitNulls.monitor)
        assertNull(explicitNulls.policy)

        val malformed =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-9",
                  "phase": "active",
                  "live": true,
                  "monitor": {"policy": null, "online": true},
                  "services": [],
                  "decision": {"tier": null, "source": "Prism", "probabilities": {"safe": 0.5}},
                  "transcript": [],
                  "audit": [
                    null,
                    "bad",
                    {"message": null, "tier": "info", "at": 100},
                    {"message": "missing tier", "at": 100},
                    {"message": "bad at", "tier": "info", "at": "100"},
                    {"message": "float at", "tier": "info", "at": 100.5},
                    {"message": "bool at", "tier": "info", "at": true},
                    {"message": "ok", "tier": "safe", "at": 1700000000000}
                  ]
                }
                """.trimIndent(),
            )
        assertTrue(malformed.monitor)
        assertNull(malformed.policy)
        assertNull(malformed.decision)
        assertEquals(listOf(AuditEntry("ok", "safe", 1_700_000_000_000L)), malformed.audit)

        val filteredProbabilities =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-10",
                  "phase": "active",
                  "live": true,
                  "monitor": true,
                  "services": [],
                  "decision": {
                    "tier": "confirm",
                    "source": "Prism",
                    "probabilities": {"safe": "0.1", "confirm": 0.8, "block": null, "bad": -0.2, "over": 1.1, "flag": true}
                  },
                  "transcript": [],
                  "audit": "not-an-array"
                }
                """.trimIndent(),
            )
        assertTrue(filteredProbabilities.monitor)
        assertNull(filteredProbabilities.policy)
        assertEquals(
            Decision("confirm", "Prism", mapOf("confirm" to 0.8)),
            filteredProbabilities.decision,
        )
        assertTrue(filteredProbabilities.audit.isEmpty())

        val blankPolicyAndSource =
            Controller.parseRoom(
                """
                {
                  "revision": "rev-11",
                  "phase": "standby",
                  "live": false,
                  "monitor": {"policy": ""},
                  "services": [],
                  "decision": {"tier": "safe", "source": null, "probabilities": {}},
                  "transcript": [],
                  "audit": []
                }
                """.trimIndent(),
            )
        assertNull(blankPolicyAndSource.policy)
        assertNull(blankPolicyAndSource.decision)
    }

    @Test
    fun watchSendsBasicAuthAndReceivesSnapshotsAndChanges() {
        controller.close()
        controller = Controller(origin(), "operator-password")
        val received = CopyOnWriteArrayList<Room>()
        val clientMessages = CopyOnWriteArrayList<String>()
        val twoSnapshots = CountDownLatch(2)
        val serverClosed = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(sandboxJson(phase = "standby"))
                        webSocket.send(monitorJson())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        clientMessages.add(text)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        serverClosed.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        serverClosed.countDown()
                    }
                },
            ),
        )

        val cancel =
            controller.watch(
                onRoom = { room ->
                    received.add(room)
                    twoSnapshots.countDown()
                },
                onClosed = { closedCount.incrementAndGet() },
            )

        assertTrue("expected two room snapshots", twoSnapshots.await(5, TimeUnit.SECONDS))
        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertEquals("/api/live", recorded.path)
        assertEquals(
            Credentials.basic("nightshift", "operator-password"),
            recorded.getHeader("Authorization"),
        )
        assertEquals(2, received.size)
        assertEquals("rev-1", received[0].revision)
        assertEquals("standby", received[0].phase)
        assertEquals("rev-2", received[1].revision)
        assertEquals("active", received[1].phase)
        assertTrue(received[1].monitor)
        assertEquals("assisted", received[1].policy)
        assertEquals("approve-1", received[1].pending?.id)
        assertTrue(clientMessages.isEmpty())

        cancel()
        assertTrue("expected server socket shutdown", serverClosed.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(0, closedCount.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun watchIgnoresMalformedPayloadsAndContinuesStreaming() {
        val received = CopyOnWriteArrayList<Room>()
        val validSnapshot = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("not json")
                        webSocket.send("{}")
                        webSocket.send("""{"revision":"bad","phase":"active"}""")
                        webSocket.send(sandboxJson(phase = "recovered"))
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        serverClosed.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        serverClosed.countDown()
                    }
                },
            ),
        )

        val cancel =
            controller.watch(
                onRoom = { room ->
                    received.add(room)
                    validSnapshot.countDown()
                },
                onClosed = { closedCount.incrementAndGet() },
            )

        assertTrue("expected valid snapshot after malformed frames", validSnapshot.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(1, received.size)
        assertEquals("recovered", received[0].phase)
        assertEquals(0, closedCount.get())

        cancel()
        assertTrue(serverClosed.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(0, closedCount.get())
    }

    @Test
    fun watchNotifiesOnServerCloseWithoutReconnecting() {
        val received = CopyOnWriteArrayList<Room>()
        val snapshot = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(sandboxJson(phase = "ringing"))
                        webSocket.close(1000, "bye")
                    }
                },
            ),
        )

        controller.watch(
            onRoom = { room ->
                received.add(room)
                snapshot.countDown()
            },
            onClosed = {
                closedCount.incrementAndGet()
                closedLatch.countDown()
            },
        )

        assertTrue(snapshot.await(5, TimeUnit.SECONDS))
        assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(1, received.size)
        assertEquals("ringing", received[0].phase)
        assertEquals(1, closedCount.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun watchDoesNotFollowRedirects() {
        val closedLatch = CountDownLatch(1)
        val closedCount = AtomicInteger(0)
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", origin() + "/api/live"),
        )

        controller.watch(
            onRoom = { fail("unexpected room on redirect") },
            onClosed = {
                closedCount.incrementAndGet()
                closedLatch.countDown()
            },
        )

        assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
        Thread.sleep(150)
        assertEquals(1, closedCount.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun closeCancelsActiveWatchAndPreventsNewWatches() {
        val opened = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        opened.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        serverClosed.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        serverClosed.countDown()
                    }
                },
            ),
        )

        controller.watch(
            onRoom = {},
            onClosed = { closedCount.incrementAndGet() },
        )

        assertTrue(opened.await(5, TimeUnit.SECONDS))
        controller.close()
        assertTrue(serverClosed.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(0, closedCount.get())

        val lateCancel = controller.watch(onRoom = {}, onClosed = { closedCount.incrementAndGet() })
        lateCancel()
        Thread.sleep(100)
        assertEquals(0, closedCount.get())
        assertEquals(1, server.requestCount)
    }

    private fun origin(): String = "http://127.0.0.1:${server.port}"

    private fun sandboxJson(phase: String = "standby", repair: String? = null): String {
        val repairJson = if (repair == null) "null" else "\"$repair\""
        return """
        {
          "revision": "rev-1",
          "phase": "$phase",
          "scenario": null,
          "live": false,
          "services": [{"id":"nginx","name":"Nginx","status":"healthy","detail":"200 OK"}],
          "pending": null,
          "decision": null,
          "transcript": [{"id":"line-1","speaker":"Nightshift","text":"Ready."}],
          "audit": [],
          "triage": null,
          "repair": $repairJson
        }
        """.trimIndent()
    }

    private fun monitorJson(): String =
        """
        {
          "revision": "rev-2",
          "phase": "active",
          "live": true,
          "monitor": {"policy":"assisted","online":true},
          "services": [{"id":"worker","name":"Demo worker","status":"critical","detail":"unreachable"}],
          "pending": {"id":"approve-1","action":"restart_worker","label":"Restart worker","expires":1700000045.0},
          "transcript": [{"id":"line-2","speaker":"You","text":"Restart worker"}],
          "triage": "Probe",
          "repair": "Restart worker"
        }
        """.trimIndent()
}
