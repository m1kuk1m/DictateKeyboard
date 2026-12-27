/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class GeminiModeTest : FunSpec({

    test("ModelCatalog.GEMINI includes gemini-transcribe-1 and gemini-transcribe-live-1") {
        ModelCatalog.idsOf("gemini", ModelRole.TRANSCRIPTION) shouldContain "gemini-transcribe-1"
        ModelCatalog.idsOf("gemini", ModelRole.REALTIME) shouldContain "gemini-transcribe-live-1"
        ProviderRegistry.isGeminiTranscribeModel("gemini-transcribe-1") shouldBe true
        ProviderRegistry.isGeminiTranscribeModel("gemini-transcribe-live-1") shouldBe true
    }

    test("Gemini Interactions batch sends smart or verbatim mode according to TranscriptionRequest.geminiMode") {
        MockWebServer().use { server ->
            val audio = File.createTempFile("gemini-mode-test", ".wav").apply {
                writeBytes(ByteArray(64) { 1 })
                deleteOnExit()
            }
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/v1beta/openai/").toString(),
                    apiKey = "test-key",
                    transcriptionApi = TranscriptionApi.GEMINI_GENERATE_CONTENT,
                ),
            )

            repeat(2) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"steps":[{"type":"model_output","content":[{"type":"text","text":"hello"}]}]}"""),
                )
            }

            client.transcribe(TranscriptionRequest(audioFile = audio, model = "gemini-transcribe-1", geminiMode = "smart"))
            val smartReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            val smartJson = Json.parseToJsonElement(smartReq.body.readUtf8()).jsonObject
            smartJson["model"]!!.jsonPrimitive.content shouldBe "gemini-transcribe-1"
            smartJson["generation_config"]!!.jsonObject["transcription_config"]!!
                .jsonObject["mode"]!!.jsonObject["type"]!!.jsonPrimitive.content shouldBe "smart"

            client.transcribe(TranscriptionRequest(audioFile = audio, model = "gemini-transcribe-1", geminiMode = "verbatim"))
            val verbatimReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            val verbatimJson = Json.parseToJsonElement(verbatimReq.body.readUtf8()).jsonObject
            verbatimJson["generation_config"]!!.jsonObject["transcription_config"]!!
                .jsonObject["mode"]!!.jsonObject["type"]!!.jsonPrimitive.content shouldBe "verbatim"
        }
    }

    test("Gemini Live verbatim mode sends VERBATIM and appends per-turn finals") {
        val appended = mutableListOf<String>()
        val replaced = mutableListOf<String>()
        val latch = CountDownLatch(2)
        val callbacks = object : RealtimeCallbacks {
            override fun onPartial(text: String) = Unit
            override fun onFinalSegment(text: String) {
                synchronized(appended) { appended += text }
                latch.countDown()
            }
            override fun onTranscriptReplaced(text: String) {
                synchronized(replaced) { replaced += text }
            }
            override fun onError(t: Throwable) = Unit
            override fun onClosed() = Unit
        }

        val setupFrames = LinkedBlockingQueue<String>()
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        setupFrames += text
                        webSocket.send("""{"setupComplete":{}}""")
                        webSocket.send("""{"serverContent":{"inputTranscription":{"text":${JsonPrimitive("First turn.")}}}}""")
                        webSocket.send("""{"serverContent":{"inputTranscription":{"text":${JsonPrimitive("Second turn.")}}}}""")
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                }),
            )

            val session = RealtimeClient.open(
                RealtimeApi.GEMINI,
                "gemini-key",
                "gemini-transcribe-live-1",
                "zh",
                callbacks,
                baseUrl = "ws://${server.hostName}:${server.port}/live",
                geminiMode = "verbatim",
            )
            latch.await(5, TimeUnit.SECONDS) shouldBe true
            session.cancel()

            val setup = Json.parseToJsonElement(setupFrames.poll(5, TimeUnit.SECONDS)!!).jsonObject["setup"]!!.jsonObject
            setup["model"]!!.jsonPrimitive.content shouldBe "models/gemini-transcribe-live-1"
            setup["inputAudioTranscription"]!!.jsonObject["mode"]!!.jsonPrimitive.content shouldBe "VERBATIM"
            appended shouldContainExactly listOf("First turn.", "Second turn.")
            replaced.shouldBeEmpty()
        }
    }
})
