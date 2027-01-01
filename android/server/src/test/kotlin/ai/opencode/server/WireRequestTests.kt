package ai.opencode.server

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.live.LOCATION_BOOT_TIMEOUT
import ai.opencode.server.live.WAIT_POLL_TIMEOUT
import ai.opencode.server.live.awaitResponse
import ai.opencode.server.model.FileReadTarget
import ai.opencode.server.model.OpenCodeAutocompleteMentions
import ai.opencode.server.model.OpenCodeAutomationCreateInput
import ai.opencode.server.model.OpenCodeAutomationExpiryInput
import ai.opencode.server.model.OpenCodeAutomationPromptActionInput
import ai.opencode.server.model.OpenCodeAutomationTargetInput
import ai.opencode.server.model.OpenCodeAutomationTriggerInput
import ai.opencode.server.model.OpenCodeAutomationUpdateInput
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeGoal
import ai.opencode.server.model.OpenCodeOutgoingAttachment
import ai.opencode.server.model.OpenCodeJob
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeShell
import ai.opencode.server.model.OpenCodeShellOutputPage
import ai.opencode.server.model.StressTestConfig
import ai.opencode.server.model.StressTestRequestStatus
import ai.opencode.server.model.StressTestStatus
import ai.opencode.server.model.StressTestSummary
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody

/** Exact request bodies and failure handling for the live HTTP transport, captured below OkHttp. */
class WireRequestTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private suspend fun <T> withFixture(fixture: WireFixture, block: suspend (WireFixture) -> T): T =
        try { block(fixture) } finally { fixture.close() }

    private suspend fun expectClientError(block: suspend () -> Unit): OpenCodeClientError {
        try {
            block()
        } catch (error: OpenCodeClientError) {
            return error
        }
        fail("Expected an OpenCodeClientError")
        throw AssertionError()
    }

    private fun automationCreateInput() = OpenCodeAutomationCreateInput(
        name = "Build watch",
        trigger = OpenCodeAutomationTriggerInput.every("1 hour", "UTC"),
        action = OpenCodeAutomationPromptActionInput(
            prompt = "Check build",
            to = OpenCodeAutomationTargetInput.session("ses_1"),
        ),
        directory = "/work/repo",
    )

    private fun automationRow(
        id: String = "aut_1",
        action: String = """{"type":"prompt","prompt":"Check build","to":{"session":"ses_1"}}""",
        trigger: String = """{"type":"every","every":"1 hour","tz":"UTC"}""",
        status: String = "active",
    ): String = """
        {"id":"$id","name":"$id","projectID":"project","directory":"/work/repo","trigger":$trigger,"tz":"UTC","action":$action,"status":"$status","runCount":0,"time":{"created":1795644290720,"updated":1795644290720}}
    """.trimIndent()

    private fun stressTestRunResponse(id: String = "run_1", status: String = "running"): String =
        """{"data":{"id":"$id","status":"$status","config":{"model":{"id":"gpt-5.4","providerID":"openai"},"slots":4,"contextTokens":8192,"cycles":3},"createdAt":1000,"results":[]}}"""

    @Test
    fun aSendToAFolderThatIsGoneSaysSo() = runTest {
        val body = """{"_tag":"LocationNotFoundError","location":{"directory":"/work/linked"},"message":"Location not found: /work/linked"}"""
        withFixture(WireFixture { Reply.Json(404, body) }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.sendPrompt(fixture.server, "ses_1", "hello", emptyList(), emptyList(), "msg_1", OpenCodeDelivery.Steer)
            }
            assertTrue(error.isLocationMissing)
            assertEquals(404, error.statusCode)
            assertEquals(OpenCodeClientError.FOLDER_GONE_MESSAGE, error.message)
        }
        // A bare 404 (a missing route or message) isn't a missing folder.
        assertFalse(OpenCodeClientError.isLocationMissing(status = 404, body = ByteArray(0)))
        assertFalse(OpenCodeClientError.isLocationMissing(status = 404, body = """{"_tag":"NotFoundError"}""".encodeToByteArray()))
        assertFalse(OpenCodeClientError.isLocationMissing(status = 400, body = """{"_tag":"LocationNotFoundError"}""".encodeToByteArray()))
    }

    @Test
    fun aCommandTheServerRejectsShowsTheServersReason() = runTest {
        val body = """{"_tag":"CommandExecutionError","command":"goal","message":"A goal objective is limited to 4000 characters (got 4001)."}"""
        withFixture(WireFixture { Reply.Json(500, body) }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.sendCommand(fixture.server, "ses_1", "goal", "x".repeat(4001), OpenCodeAutocompleteMentions(), OpenCodeDelivery.Steer)
            }
            assertEquals(500, error.statusCode)
            assertEquals("A goal objective is limited to 4000 characters (got 4001).", error.message)
        }
        withFixture(WireFixture { Reply.Json(500, """{"_tag":"UnknownError","message":"boom"}""") }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.sendCommand(fixture.server, "ses_1", "goal", "ship it", OpenCodeAutocompleteMentions(), OpenCodeDelivery.Steer)
            }
            assertEquals("The server returned HTTP 500.", error.message)
        }
        val refused = """{"_tag":"InvalidRequestError","message":"Missing required form field: region","kind":"integration_authorization"}"""
        withFixture(WireFixture { Reply.Json(400, refused) }) { fixture ->
            val error = expectClientError { OpenCodeClient.liveValue.connectIntegrationKey(fixture.server, "azure", "sk-1", emptyMap()) }
            assertEquals("Missing required form field: region", error.message)
        }
    }

    @Test
    fun movingASessionPostsItsNewFolderOnce() = runTest {
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            OpenCodeClient.liveValue.moveSession(fixture.server, "ses_1", "/work/repo")

            val request = fixture.requests.first()
            assertEquals(1, fixture.requests.size)
            assertEquals("POST /api/session/ses_1/move", request.route)
            assertEquals(json("""{"directory":"/work/repo"}"""), request.json())
        }
    }

    @Test
    fun pushRegistrationSendsTheCallbackAndReadsTheServerKey() = runTest {
        withFixture(WireFixture { Reply.Json(200, """{"data":{"publicKey":"server-public"}}""") }) { fixture ->
            val url = "https://relay.example/v2/notify/sealed"
            val key = OpenCodeClient.liveValue.registerPushDevice(fixture.server, "device", url, 1795644290720, "phone-public", "Pixel 8", "attention")
            assertEquals("server-public", key)
            val request = fixture.requests.first()
            assertEquals("PUT /api/experimental/push/device/device", request.route)
            assertEquals(
                json("""{"callbackURL":"$url","expiresAt":1795644290720,"publicKey":"phone-public","platform":"android","name":"Pixel 8","settings":{"default":"attention"}}"""),
                request.json(),
            )
        }
    }

    @Test
    fun mutingASessionsPushesSetsThisPhonesBellToNone() = runTest {
        withFixture(WireFixture { Reply.Json(200, """{"data":{"level":"none"}}""") }) { fixture ->
            OpenCodeClient.liveValue.setPushSessionMuted(fixture.server, "device", "ses_1", true)
            val request = fixture.requests.first()
            assertEquals("PUT /api/experimental/push/device/device/session/ses_1", request.route)
            assertEquals(json("""{"level":"none"}"""), request.json())
        }
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            OpenCodeClient.liveValue.setPushSessionMuted(fixture.server, "device", "ses_1", false)
            assertEquals("DELETE /api/experimental/push/device/device/session/ses_1", fixture.requests.first().route)
        }
    }

    @Test
    fun mutedPushSessionsAreThisPhonesBellsAtNone() = runTest {
        val reply = """{"data":{"settings":{"default":"all"},"sessions":{"ses_shared":{"level":"none"}},"devices":[
            {"id":"other","name":"Tablet","platform":"android","settings":{"default":"all"},"paused":false,"sessions":{"ses_other":{"level":"none"}}},
            {"id":"device","name":"Pixel 8","platform":"android","settings":{"default":"all"},"paused":false,"sessions":{"ses_1":{"level":"none"},"ses_2":{"level":"all","until":1795644290720}}}
        ]}}"""
        withFixture(WireFixture { Reply.Json(200, reply) }) { fixture ->
            assertEquals(setOf("ses_1"), OpenCodeClient.liveValue.mutedPushSessions(fixture.server, "device"))
            assertEquals("GET /api/experimental/push", fixture.requests.first().route)
            assertEquals(null, OpenCodeClient.liveValue.mutedPushSessions(fixture.server, "unregistered"))
        }
    }

    /** Stop asks the server to resume steering messages, as the web app and the TUI do, and reads whether a run was going. */
    @Test
    fun interruptResumesSteeringAndReadsWhetherARunWasGoing() = runTest {
        for (interrupted in listOf(true, false)) {
            withFixture(WireFixture { Reply.Json(200, """{"interrupted":$interrupted}""") }) { fixture ->
                val result = OpenCodeClient.liveValue.interrupt(fixture.server, "ses_1")

                assertEquals(interrupted, result)
                val request = fixture.requests.first()
                assertEquals(1, fixture.requests.size)
                assertEquals("POST", request.method)
                assertEquals("/api/session/ses_1/interrupt", request.path)
                assertEquals(listOf("resume" to "true"), request.queryItems)
            }
        }
    }

    @Test
    fun interruptWithoutItsAnswerIsAnError() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            expectClientError { OpenCodeClient.liveValue.interrupt(fixture.server, "ses_1") }
        }
    }

    @Test
    fun sendsWithoutACallbackCarryNoNotificationMetadata() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            OpenCodeClient.liveValue.sendDeliveredPrompt(fixture.server, "ses_1", "steer", OpenCodeDelivery.Steer)

            val body = fixture.requests.first().json()
            assertNull(body["metadata"])
        }
    }

    @Test
    fun composerPromptPostsFilesAndExplicitDelivery() = runTest {
        for (delivery in listOf(OpenCodeDelivery.Steer, OpenCodeDelivery.Queue)) {
            withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
                val image = OpenCodeOutgoingAttachment(
                    data = byteArrayOf(1, 2), mime = "image/png", videoDuration = 4.0,
                    localVideoURI = "content://media/example/movie",
                )

                OpenCodeClient.liveValue.sendPrompt(fixture.server, "ses_1", "hello", listOf(image), emptyList(), "msg_1", delivery)

                val request = fixture.requests.first()
                assertEquals(1, fixture.requests.size)
                assertEquals("POST", request.method)
                assertEquals("/api/session/ses_1/prompt", request.path)
                assertEquals(
                    json("""{"id":"msg_1","text":"hello","files":[{"uri":"${image.dataURL}"}],"delivery":"${delivery.rawValue}"}"""),
                    request.json(),
                )
            }
        }
    }

    @Test
    fun voicePromptPostsDeliveryWithGeneratedID() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            val messageID = OpenCodeClient.liveValue.sendDeliveredPrompt(fixture.server, "ses_1", "steer", OpenCodeDelivery.Steer)

            val request = fixture.requests.first()
            assertTrue(messageID.startsWith("msg_"))
            assertEquals("/api/session/ses_1/prompt", request.path)
            assertEquals(json("""{"id":"$messageID","text":"steer","delivery":"steer"}"""), request.json())
        }
    }

    /** SMIOpenCode fork: pausing one queued message patches its inbox row. */
    @Test
    fun pausingAPendingInputPatchesTheRow() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            OpenCodeClient.liveValue.setPendingInputPaused(fixture.server, "ses_1", "msg_q", true)

            val request = fixture.requests.first()
            assertEquals("PATCH", request.method)
            assertEquals("/api/session/ses_1/inbox/msg_q", request.path)
            assertEquals(json("""{"paused":true}"""), request.json())
        }
    }

    /** SMIOpenCode fork: pause-all patches the session's queue. */
    @Test
    fun queuePausePatchesTheSessionQueue() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            OpenCodeClient.liveValue.setQueuePaused(fixture.server, "ses_1", false)

            val request = fixture.requests.first()
            assertEquals("PATCH", request.method)
            assertEquals("/api/session/ses_1/queue", request.path)
            assertEquals(json("""{"paused":false}"""), request.json())
        }
    }

    @Test
    fun runningShellsReadOnlyTheSessionLocation() = runTest {
        val fixture = WireFixture {
            Reply.Json(200, """{"location":{"directory":"/a b"},"data":[{"id":"sh_1","status":"running","command":"bun dev","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/o","metadata":{"sessionID":"ses_1"},"time":{"started":1}},{"id":"sh_2","status":"exited","command":"ls","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/p","metadata":{},"time":{"started":1}}]}""")
        }
        withFixture(fixture) {
            val shells = OpenCodeClient.liveValue.runningShells(fixture.server, "/a b")

            assertEquals(
                listOf(OpenCodeShell(id = "sh_1", command = "bun dev", sessionID = "ses_1", isListed = true, startedAt = Instant.ofEpochMilli(1))),
                shells,
            )
            val request = fixture.requests.first()
            assertEquals("GET", request.method)
            assertEquals("/api/shell", request.path)
            assertEquals(listOf("location[directory]" to "/a b"), request.queryItems)
        }
    }

    @Test
    fun runningJobsReadTheSessionTreeAndCancelPosts() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/experimental/job" -> Reply.Json(
                    200,
                    """{"data":[{"kind":"codemode","id":"cm_1","sessionID":"ses_1","status":"running","time":{"started":5}},{"kind":"subagent","id":"job_2","sessionID":"ses_1","status":"running","childSessionID":"ses_2","agent":"general","description":"Look","time":{"started":6}}]}""",
                )
                else -> Reply.Json(204, "")
            }
        }
        withFixture(fixture) {
            val jobs = OpenCodeClient.liveValue.runningJobs(fixture.server, "ses_1")
            assertEquals(
                listOf(
                    OpenCodeJob(id = "cm_1", kind = OpenCodeJob.Kind.CodeMode, sessionID = "ses_1", isRunning = true, startedAt = Instant.ofEpochMilli(5)),
                    OpenCodeJob(
                        id = "job_2", kind = OpenCodeJob.Kind.Subagent, sessionID = "ses_1", isRunning = true,
                        childSessionID = "ses_2", startedAt = Instant.ofEpochMilli(6),
                    ),
                ),
                jobs,
            )
            OpenCodeClient.liveValue.cancelJob(fixture.server, "cm_1")

            val requests = fixture.requests
            assertEquals(listOf("GET /api/experimental/job", "POST /api/experimental/job/cm_1/cancel"), requests.map { it.route })
            assertEquals(listOf("sessionID" to "ses_1", "descendants" to "true", "status" to "running"), requests[0].queryItems)
            assertTrue(requests[1].queryItems.isEmpty())
        }
    }

    @Test
    fun goalReadPostsTheSessionToTheGoalRPC() = runTest {
        var reply = """{"output":{"id":"g","objective":"Ship it","status":"complete","reason":"Done","rounds":0,"maxRounds":50,"boot":"b","updatedAt":7}}"""
        val fixture = WireFixture { Reply.Json(200, reply) }
        withFixture(fixture) {
            assertEquals(
                OpenCodeGoal(objective = "Ship it", status = OpenCodeGoal.Status.Complete, reason = "Done"),
                OpenCodeClient.liveValue.goal(fixture.server, "/work/repo", "ses_1"),
            )
            reply = """{"output":null}"""
            assertNull(OpenCodeClient.liveValue.goal(fixture.server, "/work/repo", "ses_1"))

            val request = fixture.requests.first()
            assertEquals("POST /api/rpc/opencode.goal/get", request.route)
            assertEquals(listOf("location[directory]" to "/work/repo"), request.queryItems)
            assertEquals(json("""{"input":{"sessionID":"ses_1"}}"""), request.json())
        }
    }

    @Test
    fun generatePostsThePromptToTheSession() = runTest {
        val fixture = WireFixture { Reply.Json(200, """{"data":{"text":"Because the mock was stale.","tokens":{"input":9,"output":5},"cost":0.001}}""") }
        withFixture(fixture) {
            assertEquals("Because the mock was stale.", OpenCodeClient.liveValue.generate(fixture.server, "ses_1", "Why did it fail?"))

            val request = fixture.requests.single()
            assertEquals("POST /api/session/ses_1/generate", request.route)
            assertEquals(json("""{"prompt":"Why did it fail?"}"""), request.json())
        }
    }

    @Test
    fun shellDetailOutputAndStopUseTheShellRoutes() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/shell/sh_1" ->
                    Reply.Json(200, """{"location":{"directory":"/a b"},"data":{"id":"sh_1","status":"exited","command":"bun test","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/o","exit":1,"metadata":{"sessionID":"ses_1"},"time":{"started":1000,"completed":4000}}}""")
                "GET" to "/api/shell/sh_1/output" ->
                    Reply.Json(200, """{"location":{"directory":"/a b"},"data":{"output":"FAIL\n","cursor":105,"size":105,"truncated":false}}""")
                else -> Reply.Json(204, "")
            }
        }
        withFixture(fixture) {
            val shell = OpenCodeClient.liveValue.shell(fixture.server, "/a b", "sh_1")
            assertEquals(OpenCodeShell.Status.Exited, shell.status)
            assertEquals(1, shell.exitCode)
            assertEquals(Instant.ofEpochSecond(1), shell.startedAt)
            assertEquals(Instant.ofEpochSecond(4), shell.completedAt)
            val page = OpenCodeClient.liveValue.shellOutput(fixture.server, "/a b", "sh_1", 100, 65_536)
            assertEquals(OpenCodeShellOutputPage(output = "FAIL\n", cursor = 105, size = 105), page)
            OpenCodeClient.liveValue.stopShell(fixture.server, "/a b", "sh_1")
            OpenCodeClient.liveValue.moveToBackground(fixture.server, "ses_1")

            val requests = fixture.requests
            assertEquals(
                listOf("GET /api/shell/sh_1", "GET /api/shell/sh_1/output", "DELETE /api/shell/sh_1", "POST /api/session/ses_1/background"),
                requests.map { it.route },
            )
            assertEquals(
                listOf("location[directory]" to "/a b", "cursor" to "100", "limit" to "65536"),
                requests[1].queryItems,
            )
            assertEquals(listOf("location[directory]" to "/a b"), requests[2].queryItems)
        }
    }

    @Test
    fun serverEndpointReplacesPathQueryAndFragment() {
        val server = OpenCodeServer(url = "  https://host.example:4096/base?token=x#part \n", username = "u", password = "p")
        assertEquals("https://host.example:4096/api/event", server.endpoint("/api/event")?.toString())
        assertEquals(
            "https://host.example:4096/api/model?directory=/a%20b",
            server.endpoint("/api/model", listOf("directory" to "/a b"))?.toString(),
        )
        assertEquals("Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray()), server.basicAuthorization)
        assertNull(OpenCodeServer(url = "https://host.example", username = "u", password = "").basicAuthorization)
        for (url in listOf("ftp://example.invalid", "https://", "not a url")) {
            assertNull(url, OpenCodeServer(url = url, username = "", password = "").endpoint("/api/event"))
        }
    }

    @Test
    fun scopedDirectoryListUsesTheSessionLocationAndReturnsFiles() = runTest {
        val fixture = WireFixture {
            Reply.Json(
                200,
                """{"location":{"directory":"/work/proj"},"data":[{"path":"src/nested/","type":"directory"},{"path":"src/README.md","type":"file"},{"path":"../secret.txt","type":"file"},{"path":"../outside/","type":"directory"},{"path":"./","type":"directory"}]}""",
            )
        }
        withFixture(fixture) {
            val listing = OpenCodeClient.liveValue.listDirectoryScoped(fixture.server, "/work/proj", "src")
            assertEquals(listOf("location[directory]" to "/work/proj", "path" to "src"), fixture.requests.single().queryItems)
            assertEquals(listOf("/work/proj/src/nested"), listing.folders.map { it.replace('\\', '/') })
            assertEquals(listOf("/work/proj/src/README.md"), listing.files.map { it.replace('\\', '/') })
        }
    }

    @Test
    fun scopedDirectoryListRejectsPathsOutsideTheLocation() = runTest {
        val fixture = WireFixture { error("An invalid path must not be requested") }
        withFixture(fixture) {
            expectClientError {
                OpenCodeClient.liveValue.listDirectoryScoped(fixture.server, "/work/proj", "../secret")
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun scopedDirectoryListSendsACanonicalRelativePath() = runTest {
        val fixture = WireFixture {
            Reply.Json(200, """{"location":{"directory":"C:/work/proj"},"data":[]}""")
        }
        withFixture(fixture) {
            val listing = OpenCodeClient.liveValue.listDirectoryScoped(
                fixture.server,
                "C:\\work\\proj",
                "C:/work/proj/src",
            )
            assertEquals(
                listOf("location[directory]" to "C:\\work\\proj", "path" to "src"),
                fixture.requests.single().queryItems,
            )
            assertEquals("C:/work/proj/src", listing.directory.replace('\\', '/'))
        }
    }

    @Test
    fun scopedDirectoryListRejectsAmbiguousWindowsPaths() = runTest {
        val fixture = WireFixture { error("An ambiguous path must not be requested") }
        withFixture(fixture) {
            for (path in listOf("C:..\\secret", "\\\\server\\share\\secret", "//server/share/secret")) {
                expectClientError {
                    OpenCodeClient.liveValue.listDirectoryScoped(fixture.server, "C:\\work\\proj", path)
                }
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun createDirectoryResolvesTheSelectedFolderWithoutInheritingItsAncestor() = runTest {
        val fixture = WireFixture { request ->
            when (request.path) {
                "/api/experimental/fs/mkdir" -> Reply.Json(
                    200,
                    """{"location":{"directory":"/work/current"},"data":{"path":"/work/new project"}}""",
                )
                "/api/location" -> Reply.Json(
                    200,
                    """{"directory":"/work/new project","project":{"id":"p-root","directory":"/work","canonical":"/work"}}""",
                )
                else -> error("Unexpected ${request.route}")
            }
        }
        withFixture(fixture) {
            val directory = OpenCodeClient.liveValue.createDirectory(fixture.server, "/work/current", "/work", "new project")
            val project = OpenCodeClient.liveValue.resolveLocation(fixture.server, directory)

            assertEquals("/work/new project", directory)
            assertEquals("folder:/work/new project", project.id)
            assertEquals("new project", project.name)
            assertEquals("/work/new project", project.directory)
            assertEquals(listOf("POST /api/experimental/fs/mkdir", "GET /api/location"), fixture.requests.map { it.route })
            assertEquals(
                listOf("location[directory]" to "/work/current", "path" to "/work", "name" to "new project"),
                fixture.requests[0].queryItems,
            )
            assertEquals(listOf("location[directory]" to "/work/new project"), fixture.requests[1].queryItems)
            assertEquals("Basic dXNlcjpzZWNyZXQ=", fixture.requests[0].header("Authorization"))
        }
    }

    @Test
    fun resolveLocationKeepsTheIdentityOfAnExactProjectRoot() = runTest {
        val fixture = WireFixture {
            Reply.Json(
                200,
                """{"directory":"/work/repo","project":{"id":"p-repo","directory":"/work/repo","canonical":"/work/repo"}}""",
            )
        }
        withFixture(fixture) {
            val project = OpenCodeClient.liveValue.resolveLocation(fixture.server, "/work/repo")
            assertEquals("p-repo", project.id)
            assertEquals("repo", project.name)
            assertEquals("/work/repo", project.directory)
        }
    }

    @Test
    fun resolveLocationUsesFolderIdentityForAnotherCheckout() = runTest {
        val fixture = WireFixture {
            Reply.Json(
                200,
                """{"directory":"/work/feature","project":{"id":"p-shared","directory":"/work/feature","canonical":"/work/main"}}""",
            )
        }
        withFixture(fixture) {
            val project = OpenCodeClient.liveValue.resolveLocation(fixture.server, "/work/feature")
            assertEquals("folder:/work/feature", project.id)
            assertEquals("feature", project.name)
            assertEquals("/work/feature", project.directory)
        }
    }

    @Test
    fun workspaceFileReadUsesTheConfinedReaderAndReturnsBytes() = runTest {
        val fixture = WireFixture {
            Reply.Json(200, "<html><script src=\"app.js\"></script></html>", mapOf("Content-Type" to "text/html"))
        }
        withFixture(fixture) {
            val bytes = OpenCodeClient.liveValue.readFileBytes(fixture.server, "/work/proj", "index.html")
            assertEquals("<html><script src=\"app.js\"></script></html>", bytes.decodeToString())
            val request = fixture.requests.single()
            assertEquals("/api/fs/read/index.html", request.path)
            assertEquals(listOf("location[directory]" to "/work/proj"), request.queryItems)
            assertEquals("Basic dXNlcjpzZWNyZXQ=", request.header("Authorization"))
        }
    }

    @Test
    fun workspaceFileReadRejectsPathsOutsideTheLocation() = runTest {
        val fixture = WireFixture { error("An invalid path must not be requested") }
        withFixture(fixture) {
            expectClientError {
                OpenCodeClient.liveValue.readFileBytes(fixture.server, "/work/proj", "../secret.txt")
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun imageRequestReadsProjectFilesThroughTheServer() {
        val server = OpenCodeServer(url = "https://host.example:4096", username = "u", password = "p")
        val file = server.imageRequest("/work/proj/shots/a b/ü 100%.png", "/work/proj")
        assertEquals(
            "https://host.example:4096/api/fs/read/shots/a%20b/%C3%BC%20100%25.png?location%5Bdirectory%5D=/work/proj",
            file?.url?.toString(),
        )
        assertEquals(server.basicAuthorization, file?.header("Authorization"))
        fun decodedPath(source: String) = server.imageRequest(source, "/work/proj")?.url?.let { "/" + it.pathSegments.joinToString("/") }
        assertEquals("/api/fs/read/a b.png", decodedPath("file:///work/proj/a%20b.png"))
        assertEquals("/api/fs/read/docs/x.png", decodedPath("sandbox:docs/x.png"))
        assertNull(server.imageRequest("/elsewhere/x.png", "/work/proj"))
        assertNull(server.imageRequest("x.png", null))

        val remote = server.imageRequest("https://cdn.example/x.png", null)
        assertEquals("https://cdn.example/x.png", remote?.url?.toString())
        assertNull(remote?.header("Authorization"))
    }

    @Test
    fun retryReadsAnOutsideMarkdownImageFromItsOwnFolderAgain() = runTest {
        withFixture(WireFixture { Reply.status(404) }) { fixture ->
            val client = OpenCodeClient.testValue
            val target = FileReadTarget("/elsewhere", "missing.png")
            repeat(2) {
                assertNull(client.markdownImage(fixture.server, "/work/proj", "/elsewhere/missing.png", target))
            }
            assertEquals(2, fixture.requests.size)
            for (request in fixture.requests) {
                assertEquals("GET /api/fs/read/missing.png", request.route)
                assertEquals(listOf("location[directory]" to "/elsewhere"), request.queryItems)
            }
        }
    }

    private fun voiceHandoff(instruction: String): String =
        "Voice delegation. The user is on a voice call with a voice agent, which hands their requests to you.\n" +
            "{\n  \"instruction\" : \"$instruction\",\n  \"transcript_delta\" : [\n\n  ]\n}"

    @Test
    fun assistantReplyStopsAtNextUserMessageSoSteersDoNotDuplicateFinalAnswer() = runTest {
        fun message(id: String, type: String, text: String?): String {
            val part = if (text == null) """{"type":"text"}""" else """{"type":"text","text":${Json.encodeToString(String.serializer(), text)}}"""
            return """{"id":"$id","type":"$type","time":{"created":1},"content":[$part]}"""
        }
        val body = """{"data":[""" + listOf(
            message("msg_a4", "assistant", "Final answer after typed steer."),
            message("msg_typed", "user", "Typed composer steer mid-run"),
            message("msg_a3", "assistant", null),
            message("msg_3", "user", voiceHandoff("Third voice request")),
            message("msg_a2", "assistant", "Interim answer for second request."),
            message("msg_2", "user", voiceHandoff("Second voice request")),
            message("msg_a1", "assistant", null),
            message("msg_1", "user", voiceHandoff("First voice request")),
        ).joinToString(",") + "]}"
        withFixture(WireFixture { Reply.Json(200, body) }) { fixture ->
            val first = OpenCodeClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_1")
            val second = OpenCodeClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_2")
            val third = OpenCodeClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_3")

            assertNull("msg_1 had no text before the next voice delegation msg_2; must not steal msg_2's reply", first)
            assertEquals("Interim answer for second request.", second)
            assertEquals(
                "A typed composer steer mid-run must still return the final assistant reply for msg_3",
                "Final answer after typed steer.",
                third,
            )
        }
    }

    @Test
    fun waitForIdleRewaitsWhenWaitTimesOutWhileSessionRemainsActive() = runTest {
        val waitAttempts = AtomicInteger(0)
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" ->
                    if (waitAttempts.incrementAndGet() < 3) Reply.Json(500, "{}") else Reply.Json(204, "")
                "GET" to "/api/session/active" -> Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                OpenCodeClient.liveValue.waitForIdle(fixture.server, "ses_1")
            }
            assertEquals(3, waitAttempts.get())
        }
    }

    @Test
    fun waitForIdleDoesNotRetryClientErrorsAndBoundsFastActiveRetries() = runTest {
        val fourXXAttempts = AtomicInteger(0)
        val activeChecks = AtomicInteger(0)
        val nonRetryable = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    fourXXAttempts.incrementAndGet()
                    Reply.Json(404, "{}")
                }
                "GET" to "/api/session/active" -> {
                    activeChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                }
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(nonRetryable) {
            expectClientError { OpenCodeClient.liveValue.waitForIdle(nonRetryable.server, "ses_1") }
            assertEquals("4xx (other than 408/429) must not retry", 1, fourXXAttempts.get())
            assertEquals(0, activeChecks.get())
        }

        val fastFailAttempts = AtomicInteger(0)
        val wedgedActiveChecks = AtomicInteger(0)
        val wedged = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    fastFailAttempts.incrementAndGet()
                    Reply.Json(500, "{}")
                }
                "GET" to "/api/session/active" -> {
                    wedgedActiveChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                }
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(wedged) {
            expectClientError {
                withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                    OpenCodeClient.liveValue.waitForIdle(wedged.server, "ses_1")
                }
            }
            assertEquals("Fast-failing /wait with active=true must terminate at the pass bound", 12, fastFailAttempts.get())
            assertEquals(11, wedgedActiveChecks.get())
        }
    }

    @Test
    fun waitForIdleReturnsImmediatelyWhenWaitFailsAndSessionIsNoLongerActive() = runTest {
        assertEquals(25.seconds, WAIT_POLL_TIMEOUT)
        val waitAttempts = AtomicInteger(0)
        val activeChecks = AtomicInteger(0)
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    waitAttempts.incrementAndGet()
                    Reply.Json(502, "{}")
                }
                "GET" to "/api/session/active" -> {
                    activeChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{}}""")
                }
                "GET" to "/api/session/ses_1/message" -> Reply.Json(
                    200,
                    """
                    {"data":[
                      {"id":"msg_a1","type":"assistant","time":{"created":2},"content":[{"type":"text","text":"Finished during the network blip."}]},
                      {"id":"msg_1","type":"user","time":{"created":1},"content":[{"type":"text","text":"Run the tests"}]}
                    ]}
                    """.trimIndent(),
                )
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                OpenCodeClient.liveValue.waitForIdle(fixture.server, "ses_1")
                val reply = OpenCodeClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_1")
                assertEquals("Finished during the network blip.", reply)
            }
            assertEquals(1, waitAttempts.get())
            assertEquals(1, activeChecks.get())
        }
    }

    @Test
    fun promptPagesKeepTheUserFilterWithEveryCursor() = runTest {
        val body = """{"data":[{"id":"msg_2","type":"user","text":"Second","time":{"created":2}},{"id":"msg_1","type":"user","text":"First","time":{"created":1}}],"cursor":{"next":"older"}}"""
        withFixture(WireFixture { Reply.Json(200, body) }) { fixture ->
            val page = OpenCodeClient.liveValue.promptPage(fixture.server, "ses_1", null)
            assertEquals(listOf("msg_1", "msg_2"), page.items.map { it.id })
            assertEquals("older", page.next)
            OpenCodeClient.liveValue.promptPage(fixture.server, "ses_1", "older")

            assertEquals(listOf("GET /api/session/ses_1/message", "GET /api/session/ses_1/message"), fixture.requests.map { it.route })
            assertEquals(listOf("user", "user"), fixture.requests.map { it.queryValue("type") })
            assertEquals(listOf("desc", null), fixture.requests.map { it.queryValue("order") })
            assertEquals(listOf(null, "older"), fixture.requests.map { it.queryValue("cursor") })
        }
    }

    @Test
    fun modelCatalogUsesLocationBootTimeout() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/model" -> Reply.Json(
                    200,
                    """{"data":[{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}]}""",
                )
                "GET" to "/api/model/default" -> Reply.Json(
                    200,
                    """{"data":{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}}""",
                )
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            val catalog = OpenCodeClient.liveValue.modelCatalog(fixture.server, "/work/cold-boot")
            assertEquals(listOf("gpt-5.4"), catalog.models.map { it.modelID })
            assertEquals("gpt-5.4", catalog.defaultModel?.modelID)
            assertEquals(listOf("GET /api/model", "GET /api/model/default"), fixture.requests.map { it.route }.sorted())
            assertTrue(fixture.requests.all { it.queryValue("location[directory]") == "/work/cold-boot" })
            assertTrue(fixture.requests.all { it.timeoutInterval == LOCATION_BOOT_TIMEOUT.inWholeMilliseconds / 1000.0 })
        }
    }

    @Test fun homeAttentionAsksHotDirectoriesAtOnce() = runBlocking {
        val fixture = WireFixture { request ->
            if (request.queryValue("location[directory]") == "/booting") {
                Reply.Open(200, "")
            } else if (request.route == "GET /api/permission/request" || request.route == "GET /api/form") {
                Reply.Json(200, """{"data":[]}""")
            } else {
                Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            val held = launch(Dispatchers.Default) { OpenCodeClient.liveValue.homeAttention(fixture.server, emptyList(), listOf("/booting", "/ready")) }
            for (attempt in 0 until 500) {
                if (fixture.requests.count { it.queryValue("location[directory]") == "/ready" } >= 2) break
                delay(10)
            }
            held.cancel()
            assertEquals(2, fixture.requests.count { it.queryValue("location[directory]") == "/ready" })
        }
    }

    @Test fun modelCatalogReadsTheListAndDefaultTogether() = runBlocking {
        val fixture = WireFixture { request -> if (request.route == "GET /api/model") Reply.Open(200, "") else Reply.Json(200, "{}") }
        withFixture(fixture) {
            val held = launch(Dispatchers.Default) { OpenCodeClient.liveValue.modelCatalog(fixture.server, "/work/held") }
            for (attempt in 0 until 500) {
                if (fixture.requests.size >= 2) break
                delay(10)
            }
            held.cancel()
            assertEquals(setOf("GET /api/model", "GET /api/model/default"), fixture.requests.map { it.route }.toSet())
        }

        val failing = WireFixture { request ->
            if (request.route == "GET /api/model") {
                Reply.Json(200, """{"data":[{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}]}""")
            } else {
                Reply.Json(404, "{}")
            }
        }
        withFixture(failing) {
            val catalog = OpenCodeClient.liveValue.modelCatalog(failing.server, "/work/no-default")
            assertEquals(listOf("gpt-5.4"), catalog.models.map { it.modelID })
            assertNull(catalog.defaultModel)
        }
    }

    /**
     * Plain HTTP reaches private networks and overlays only; the live guard refuses the rest as the
     * platform's cleartext refusal, before anything is sent.
     */
    @Test
    fun transportSecurityAllowsPrivateOverlays() {
        val allowed = listOf(
            "http://100.64.0.1:9", "http://100.96.0.1:9", "http://100.127.255.254:9",
            "http://[fc00::1]:9", "http://[fd7a:115c:a1e0::1]:9", "http://[fdff:ffff::1]:9",
            "http://peer.tailnet-0000.ts.net:9", "http://peer.netbird.cloud:9", "http://peer.netbird.selfhosted:9",
            "http://nas.home.arpa:9", "http://build.internal:9",
            // NSAllowsLocalNetworking itself: RFC 1918, loopback, unqualified and .local names.
            "http://10.0.2.2:4096", "http://192.168.1.20:4096", "http://172.31.7.134:4096", "http://127.0.0.1:4096",
            "http://my-mac:4096", "http://my-mac.local:4096",
        )
        val blocked = listOf(
            "http://100.63.255.254:9", "http://100.128.0.1:9", "http://8.8.8.8:9",
            "http://[fbff::1]:9", "http://[fe00::1]:9", "http://[2606:4700:4700::1111]:9",
            "http://opencode-ats-probe.example.com:9", "http://ts.net.example.com:9",
        )
        fun refused(address: String): Boolean {
            val client = okhttp3.OkHttpClient.Builder().addInterceptor(TransportSecurity.interceptor)
                .addInterceptor { chain ->
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(204).message("").body(ByteArray(0).toResponseBody()).build()
                }
                .build()
            return try {
                client.newCall(okhttp3.Request.Builder().url(address).build()).execute().close()
                false
            } catch (error: java.net.UnknownServiceException) {
                error.message.orEmpty().startsWith("CLEARTEXT communication to ")
            }
        }
        for (address in allowed) assertTrue("should allow $address", !refused(address))
        for (address in blocked) assertTrue("should block $address", refused(address))
        assertTrue("HTTPS is never refused", !refused("https://8.8.8.8:9"))
    }

    @Test
    fun aResponseTooLargeToHoldIsAnError() = runBlocking {
        fun call(body: okhttp3.ResponseBody, code: Int = 200): okhttp3.Call {
            val client = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(code).message("").body(body).build()
                }
                .build()
            return client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9/api/session/ses_1/message").build())
        }
        val tooLarge = "The server’s response is too large for this device."
        val error = expectClientError { call(ByteArray(17).toResponseBody()).awaitResponse(maxBytes = 16) }
        assertEquals(tooLarge, error.message)
        assertEquals(200, error.statusCode)
        assertTrue(error.serverResponseReceived)
        assertTrue(error.mayHaveReachedServer)
        val rejected = expectClientError { call(ByteArray(17).toResponseBody(), code = 400).awaitResponse(maxBytes = 16) }
        assertEquals(400, rejected.statusCode)
        assertFalse(rejected.serverResponseReceived)
        assertFalse(rejected.mayHaveReachedServer)
        val streamed = okio.Buffer().write(ByteArray(17)).asResponseBody(contentLength = -1)
        assertEquals(tooLarge, expectClientError { call(streamed).awaitResponse(maxBytes = 16) }.message)
        assertEquals(16, call(ByteArray(16).toResponseBody()).awaitResponse(maxBytes = 16).body.size)
    }

    @Test
    fun automationRoutesDecodeEveryActionAndKeepFilters() = runTest {
        val prompt = automationRow()
        val code = automationRow("aut_code", """{"type":"code","code":"return"}""")
        val shell = automationRow("aut_shell", """{"type":"shell","command":"pwd"}""")
        val future = automationRow("aut_future", """{"type":"future"}""", """{"type":"future"}""")
        val mixedTarget = automationRow(
            "aut_mixed_target",
            """{"type":"prompt","prompt":"Check","to":{"session":"ses_1","subagent":"general"}}""",
        )
        val mixedTrigger = automationRow(
            "aut_mixed_trigger",
            trigger = """{"type":"every","every":"1 hour","at":"in 10 minutes"}""",
        )
        val body = """{"data":[$prompt,$code,$shell,$future,$mixedTarget,$mixedTrigger]}"""
        withFixture(WireFixture { request ->
            if (request.path.endsWith("/aut_1")) Reply.Json(200, """{"data":$prompt}""") else Reply.Json(200, body)
        }) { fixture ->
            val client = OpenCodeClient.liveValue
            val rows = client.automations(fixture.server, "/work/repo", null)
            assertEquals(6, rows.size)
            assertTrue(rows[0].canManage)
            assertFalse(rows[1].canManage)
            assertFalse(rows[2].canManage)
            assertFalse(rows[3].canManage)
            assertFalse(rows[4].canManage)
            assertFalse(rows[5].canManage)
            client.automation(fixture.server, "aut_1")
            assertEquals("GET /api/experimental/automation", fixture.requests[0].route)
            assertEquals("/work/repo", fixture.requests[0].queryValue("directory"))
            assertEquals("GET /api/experimental/automation/aut_1", fixture.requests[1].route)
        }
    }

    @Test
    fun automationMutationsUseTheExperimentalRoutesAndBodies() = runTest {
        val row = automationRow()
        withFixture(WireFixture { request ->
            if (request.method == "DELETE") Reply.status(204) else Reply.Json(200, """{"data":$row}""")
        }) { fixture ->
            val client = OpenCodeClient.liveValue
            client.createAutomation(fixture.server, automationCreateInput())
            client.updateAutomation(
                fixture.server,
                "aut_1",
                OpenCodeAutomationUpdateInput(name = "Renamed", expires = OpenCodeAutomationExpiryInput.Clear),
            )
            client.pauseAutomation(fixture.server, "aut_1")
            client.resumeAutomation(fixture.server, "aut_1")
            client.runAutomation(fixture.server, "aut_1")
            client.deleteAutomation(fixture.server, "aut_1")

            assertEquals(
                listOf(
                    "POST /api/experimental/automation",
                    "PATCH /api/experimental/automation/aut_1",
                    "POST /api/experimental/automation/aut_1/pause",
                    "POST /api/experimental/automation/aut_1/resume",
                    "POST /api/experimental/automation/aut_1/run",
                    "DELETE /api/experimental/automation/aut_1",
                ),
                fixture.requests.map { it.route },
            )
            assertEquals(
                json("""{"name":"Build watch","trigger":{"type":"every","every":"1 hour","tz":"UTC"},"action":{"prompt":"Check build","to":{"session":"ses_1"},"type":"prompt"},"directory":"/work/repo"}"""),
                fixture.requests[0].json(),
            )
            assertEquals(json("""{"name":"Renamed","expires":false}"""), fixture.requests[1].json())
        }
    }

    @Test
    fun automationValidationErrorsKeepTheServerMessage() = runTest {
        val body = """{"_tag":"InvalidRequestError","kind":"automation","message":"Invalid duration"}"""
        withFixture(WireFixture { Reply.Json(400, body) }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.createAutomation(fixture.server, automationCreateInput())
            }
            assertEquals("Invalid duration", error.message)
        }
        val disabled = """{"_tag":"ForbiddenError","message":"Automations are disabled in this directory."}"""
        withFixture(WireFixture { Reply.Json(403, disabled) }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.createAutomation(fixture.server, automationCreateInput())
            }
            assertEquals("Automations are disabled in this directory.", error.message)
        }
    }

    @Test
    fun automationInputsKeepTheWireContractClosed() {
        assertTrue(runCatching { OpenCodeAutomationTargetInput(session = "ses_1", subagent = "general") }.isFailure)
        assertTrue(runCatching { OpenCodeAutomationTargetInput.session("not-a-session") }.isFailure)
        assertTrue(runCatching { OpenCodeAutomationTargetInput.subagent("general", "not-a-model") }.isFailure)
        assertTrue(runCatching { OpenCodeAutomationTriggerInput.every(" ", null) }.isFailure)
        val encoded = Json.encodeToString(
            OpenCodeAutomationUpdateInput.serializer(),
            OpenCodeAutomationUpdateInput(expires = OpenCodeAutomationExpiryInput.Clear),
        )
        assertEquals(json("""{"expires":false}"""), Json.parseToJsonElement(encoded))
        assertTrue(
            runCatching {
                Json.decodeFromString(OpenCodeAutomationUpdateInput.serializer(), """{"expires":true}""")
            }.isFailure,
        )
    }

    @Test
    fun automationCreateOmitsAnUnspecifiedTimezone() = runTest {
        val row = automationRow(trigger = """{"type":"every","every":"1 hour"}""")
        withFixture(WireFixture { Reply.Json(200, """{"data":$row}""") }) { fixture ->
            OpenCodeClient.liveValue.createAutomation(
                fixture.server,
                automationCreateInput().copy(trigger = OpenCodeAutomationTriggerInput.every("1 hour", null)),
            )
            assertEquals(
                json("""{"name":"Build watch","trigger":{"type":"every","every":"1 hour"},"action":{"prompt":"Check build","to":{"session":"ses_1"},"type":"prompt"},"directory":"/work/repo"}"""),
                fixture.requests.single().json(),
            )
        }
    }

    @Test
    fun automationErrorsAreScopedToTheAutomationRoute() {
        for (tag in listOf("AutomationNotFoundError", "SessionNotFoundError", "InvalidRequestError", "ForbiddenError")) {
            for (kind in listOf("automation", "Payload", "Query")) {
                val body = """{"_tag":"$tag","kind":"$kind","message":"server detail"}""".encodeToByteArray()
                assertEquals(
                    "$tag/$kind",
                    "server detail",
                    OpenCodeClientError.commandFailureMessage(body, "/api/experimental/automation/aut_1/run"),
                )
                assertNull("$tag/$kind", OpenCodeClientError.commandFailureMessage(body, "/api/session/ses_1"))
            }
        }
    }

    @Test
    fun stressTestRunPostsConfigAndOmitsUnsetOptionals() = runTest {
        val full = StressTestConfig(
            model = OpenCodeModelRef(id = "gpt-5.4", providerID = "openai", variant = "high"),
            slots = 4,
            contextTokens = 8192,
            cycles = 3,
            reasoning = "medium",
            maxOutputTokens = 2048,
            temperature = 0.25,
        )
        val minimal = StressTestConfig(
            model = OpenCodeModelRef(id = "gpt-5.4", providerID = "openai"),
            slots = 1,
            contextTokens = 1,
            cycles = 1,
        )
        withFixture(WireFixture { Reply.Json(200, stressTestRunResponse()) }) { fixture ->
            val client = OpenCodeClient.liveValue
            val started = client.stressTestRun(fixture.server, full)
            client.stressTestRun(fixture.server, minimal)

            assertTrue(started.isRunning)
            assertEquals(
                listOf("POST /api/experimental/stress-test/run", "POST /api/experimental/stress-test/run"),
                fixture.requests.map { it.route },
            )
            assertEquals(
                json("""{"model":{"id":"gpt-5.4","providerID":"openai","variant":"high"},"slots":4,"contextTokens":8192,"cycles":3,"reasoning":"medium","maxOutputTokens":2048,"temperature":0.25}"""),
                fixture.requests[0].json(),
            )
            val omitted = fixture.requests[1].json()
            assertEquals(json("""{"model":{"id":"gpt-5.4","providerID":"openai"},"slots":1,"contextTokens":1,"cycles":1}"""), omitted)
            assertFalse(omitted.containsKey("reasoning"))
            assertFalse(omitted.containsKey("maxOutputTokens"))
            assertFalse(omitted.containsKey("temperature"))
            assertFalse(omitted.getValue("model").jsonObject.containsKey("variant"))
        }
    }

    @Test
    fun stressTestGetEncodesTheRunID() = runTest {
        withFixture(WireFixture { Reply.Json(200, stressTestRunResponse()) }) { fixture ->
            val run = OpenCodeClient.liveValue.stressTestGet(fixture.server, "run/1 ?#%")
            assertEquals("run_1", run.id)
            assertEquals(
                "GET /api/experimental/stress-test/run/run%2F1%20%3F%23%25",
                fixture.requests.single().route,
            )
        }
    }

    @Test
    fun stressTestCancelAcceptsNoContent() = runTest {
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            OpenCodeClient.liveValue.stressTestCancel(fixture.server, "run_1")
            val request = fixture.requests.single()
            assertEquals("POST /api/experimental/stress-test/run/run_1/cancel", request.route)
            assertTrue(request.body.isEmpty())
        }
    }

    @Test
    fun stressTestHistoryDecodesRunsResultsAndSummary() = runTest {
        val body = """{"data":[
            {"id":"run_new","status":"completed","config":{"model":{"id":"gpt-5.4","providerID":"openai","variant":"high"},"slots":2,"contextTokens":100,"cycles":1,"reasoning":"high","maxOutputTokens":50,"temperature":0.5},"createdAt":2000.5,"finishedAt":2100.5,"results":[
                {"cycle":1,"slot":2,"status":"completed","totalMs":12.5,"ttftMs":3.5,"prefillTokensPerSecond":100.25,"decodeTokensPerSecond":50.5,"inputTokens":10,"outputTokens":5,"reasoningTokens":2},
                {"cycle":1,"slot":3,"status":"error","totalMs":20,"error":"boom"}
            ],"summary":{"requests":2,"succeeded":1,"failed":1,"totalMs":30.5,"averageTotalMs":15.25,"averageTtftMs":3.5,"averagePrefillTokensPerSecond":100.25,"averageDecodeTokensPerSecond":50.5,"inputTokens":10,"outputTokens":5,"reasoningTokens":2}},
            {"id":"run_old","status":"cancelled","config":{"model":{"id":"gpt-5.4","providerID":"openai"},"slots":1,"contextTokens":1,"cycles":1},"createdAt":1000,"error":"stopped","results":[]}
        ]}"""
        withFixture(WireFixture { Reply.Json(200, body) }) { fixture ->
            val runs = OpenCodeClient.liveValue.stressTestHistory(fixture.server)
            assertEquals(listOf("run_new", "run_old"), runs.map { it.id })
            val completed = runs.first()
            assertEquals(StressTestStatus.Completed, completed.status)
            assertTrue(completed.isTerminal)
            assertFalse(completed.isRunning)
            assertEquals(2000.5, completed.createdAt, 0.0)
            assertEquals(2100.5, requireNotNull(completed.finishedAt), 0.0)
            assertEquals(StressTestRequestStatus.Completed, completed.results[0].status)
            assertEquals(12.5, completed.results[0].totalMs, 0.0)
            assertEquals(3.5, requireNotNull(completed.results[0].ttftMs), 0.0)
            assertEquals(100.25, requireNotNull(completed.results[0].prefillTokensPerSecond), 0.0)
            assertEquals(50.5, requireNotNull(completed.results[0].decodeTokensPerSecond), 0.0)
            assertEquals(10, completed.results[0].inputTokens)
            assertEquals(5, completed.results[0].outputTokens)
            assertEquals(2, completed.results[0].reasoningTokens)
            assertNull(completed.results[0].error)
            assertEquals(StressTestRequestStatus.Error, completed.results[1].status)
            assertEquals("boom", completed.results[1].error)
            assertEquals(
                StressTestSummary(
                    requests = 2,
                    succeeded = 1,
                    failed = 1,
                    totalMs = 30.5,
                    averageTotalMs = 15.25,
                    averageTtftMs = 3.5,
                    averagePrefillTokensPerSecond = 100.25,
                    averageDecodeTokensPerSecond = 50.5,
                    inputTokens = 10,
                    outputTokens = 5,
                    reasoningTokens = 2,
                ),
                completed.summary,
            )
            assertEquals("stopped", runs[1].error)
            assertNull(runs[1].finishedAt)
            assertEquals("GET /api/experimental/stress-test/history", fixture.requests.single().route)
        }
    }

    @Test
    fun aMalformedSuccessfulMutationResponseStillRequiresReconciliation() = runTest {
        withFixture(WireFixture { Reply.Json(200, """{"data":{}}""") }) { fixture ->
            val error = expectClientError {
                OpenCodeClient.liveValue.createAutomation(fixture.server, automationCreateInput())
            }
            assertEquals(200, error.statusCode)
            assertTrue(error.serverResponseReceived)
            assertTrue(error.mayHaveReachedServer)
        }
    }
}
