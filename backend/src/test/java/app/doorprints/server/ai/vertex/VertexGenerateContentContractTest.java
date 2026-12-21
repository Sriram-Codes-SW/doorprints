/*
 * Copyright 2026 Sriram (Sriram-Codes-SW)
 *
 * This file is part of Doorprints.
 *
 * Doorprints is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, version 3 of the License.
 *
 * Doorprints is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with Doorprints (the file LICENSE;
 * the file NOTICE has additional permissions under section 7). If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package app.doorprints.server.ai.vertex;

import app.doorprints.server.ai.web.AiExceptionHandlers;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.errors.ApiException;
import app.doorprints.server.ai.ProviderErrors;
import app.doorprints.server.ai.config.AiProperties;
import app.doorprints.server.ai.rag.AskModels.ModelAnswer;
import app.doorprints.server.ai.web.AiExceptionHandler;
import app.doorprints.server.ai.web.AiUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Contract tests for chat on Vertex AI, end to end through the real stack the app uses with
 * {@code app.ai.provider=vertex}: ChatClient -> Spring AI 2.0.1 {@link GoogleGenAiChatModel} -> google-genai SDK
 * 1.65.0 {@code Client} in Vertex mode, built by {@link VertexAiConfiguration#client} -> HTTP -> a local server
 * answering {@code models.generateContent} bodies in Vertex AI's shape.
 *
 * <p>Payload provenance: the bodies follow the Vertex AI {@code GenerateContentResponse} reference and the field names
 * the SDK's Vertex converters read ({@code candidates[].content.parts[]} with {@code text} / {@code functionCall} /
 * {@code thoughtSignature}, {@code finishReason}, {@code usageMetadata} incl. {@code thoughtsTokenCount} and
 * {@code trafficType}, {@code modelVersion}, {@code createTime}, {@code responseId}) and the google.rpc error format
 * ({@code error.code/message/status/details[]}). They were NOT captured from a live Vertex call (no Google Cloud
 * access in the build environment); docs/ai/vertex-setup.md step 9 records real ones on the first run, and they should
 * replace these if anything differs.
 */
class VertexGenerateContentContractTest {

    private static final String PROJECT = "doorprints-ai";
    private static final String LOCATION = "asia-south1";
    private static final String MODEL = "gemini-3.5-flash";
    private static final String PATH = "/v1beta1/projects/" + PROJECT + "/locations/" + LOCATION
            + "/publishers/google/models/" + MODEL + ":generateContent";
    /** Built at runtime so secret scanners see no literal token. */
    private static final String TOKEN = "ya29." + "contract-test-token";
    /** A Gemini 3 thought signature (opaque base64 bytes); it must be sent back with the function call. */
    static final String THOUGHT_SIGNATURE = "CiQBjz1r9eGd26CkRhxPvg31x00tXXfWRRhw+ZyZIRV6hDf48J8SBQ==";

    static final String TEXT_RESPONSE = """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {
                        "text": "Blue gate in Indiranagar has 24x7 water [house:0b3f2c1e-5d6a-4f7b-9c8d-1e2f3a4b5c6d]."
                      }
                    ]
                  },
                  "finishReason": "STOP",
                  "avgLogprobs": -0.21474609375
                }
              ],
              "usageMetadata": {
                "promptTokenCount": 412,
                "candidatesTokenCount": 21,
                "totalTokenCount": 689,
                "trafficType": "ON_DEMAND",
                "promptTokensDetails": [
                  {
                    "modality": "TEXT",
                    "tokenCount": 412
                  }
                ],
                "candidatesTokensDetails": [
                  {
                    "modality": "TEXT",
                    "tokenCount": 21
                  }
                ],
                "thoughtsTokenCount": 256
              },
              "modelVersion": "gemini-3.5-flash",
              "createTime": "2026-09-22T06:12:31.482913Z",
              "responseId": "3_bRaNnYHdOq2PgP-L3P8Ag"
            }
            """;

    /** Structured output (the Ask feature's ModelAnswer) as plain JSON text. */
    static final String JSON_RESPONSE = """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {
                        "text": "{\\"answer\\": \\"Blue gate [house:0b3f2c1e-5d6a-4f7b-9c8d-1e2f3a4b5c6d].\\", \\"citedHouseIds\\": [\\"0b3f2c1e-5d6a-4f7b-9c8d-1e2f3a4b5c6d\\"]}"
                      }
                    ]
                  },
                  "finishReason": "STOP"
                }
              ],
              "usageMetadata": {
                "promptTokenCount": 530,
                "candidatesTokenCount": 48,
                "totalTokenCount": 578,
                "trafficType": "ON_DEMAND"
              },
              "modelVersion": "gemini-3.5-flash",
              "createTime": "2026-09-22T06:12:33.019250Z",
              "responseId": "4fbRaMbqAtOq2PgP-L3P8Ag"
            }
            """;

    /** A function call (the planner's tools), with the Gemini 3 thought signature on the functionCall part. */
    static final String FUNCTION_CALL_RESPONSE = """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {
                        "functionCall": {
                          "name": "countHouses",
                          "args": {
                            "locality": "Indiranagar"
                          }
                        },
                        "thoughtSignature": "%s"
                      }
                    ]
                  },
                  "finishReason": "STOP"
                }
              ],
              "usageMetadata": {
                "promptTokenCount": 188,
                "candidatesTokenCount": 17,
                "totalTokenCount": 301,
                "trafficType": "ON_DEMAND",
                "thoughtsTokenCount": 96
              },
              "modelVersion": "gemini-3.5-flash",
              "createTime": "2026-09-22T06:12:35.771502Z",
              "responseId": "4_bRaJ7aL9Oq2PgP-L3P8Ag"
            }
            """.formatted(THOUGHT_SIGNATURE);

    static final String AFTER_TOOL_RESPONSE = """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {
                        "text": "You have 3 saved houses in Indiranagar."
                      }
                    ]
                  },
                  "finishReason": "STOP"
                }
              ],
              "usageMetadata": {
                "promptTokenCount": 231,
                "candidatesTokenCount": 11,
                "totalTokenCount": 242,
                "trafficType": "ON_DEMAND"
              },
              "modelVersion": "gemini-3.5-flash",
              "createTime": "2026-09-22T06:12:37.104233Z",
              "responseId": "5fbRaKOyG9Oq2PgP-L3P8Ag"
            }
            """;

    /** Vertex AI's 429 (dynamic shared quota / per-minute limit). No RetryInfo detail, unlike the Gemini API. */
    static final String RESOURCE_EXHAUSTED = """
            {
              "error": {
                "code": 429,
                "message": "Resource exhausted. Please try again later. Please refer to https://cloud.google.com/vertex-ai/generative-ai/docs/error-code-429 for more details.",
                "status": "RESOURCE_EXHAUSTED"
              }
            }
            """;

    /** 403 when the service account lacks roles/aiplatform.user (IAM ErrorInfo detail). */
    static final String PERMISSION_DENIED = """
            {
              "error": {
                "code": 403,
                "message": "Permission 'aiplatform.endpoints.predict' denied on resource '//aiplatform.googleapis.com/projects/doorprints-ai/locations/asia-south1/publishers/google/models/gemini-3.5-flash' (or it may not exist).",
                "status": "PERMISSION_DENIED",
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "IAM_PERMISSION_DENIED",
                    "domain": "aiplatform.googleapis.com",
                    "metadata": {
                      "permission": "aiplatform.endpoints.predict",
                      "resource": "projects/doorprints-ai/locations/asia-south1/publishers/google/models/gemini-3.5-flash"
                    }
                  }
                ]
              }
            }
            """;

    /** 404 when the chat model is not offered in the location (e.g. a new model not yet in asia-south1). */
    static final String MODEL_NOT_FOUND = """
            {
              "error": {
                "code": 404,
                "message": "Publisher Model `projects/doorprints-ai/locations/asia-south1/publishers/google/models/gemini-3.5-flash` was not found or your project does not have access to it. Please ensure you are using a valid model version. For more information, see: https://cloud.google.com/vertex-ai/generative-ai/docs/learn/model-versions",
                "status": "NOT_FOUND"
              }
            }
            """;

    private HttpServer server;
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> requestPaths = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> apiKeyHeader = new AtomicReference<>();

    record Reply(int status, String body) {
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try {
                requestPaths.add(exchange.getRequestURI().getPath());
                requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
                var reply = replies.poll();
                if (reply == null) reply = new Reply(500, "{\"error\":{\"code\":500,\"status\":\"INTERNAL\"}}");
                var bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** The production client factory, pointed at the local server, with fixed credentials (no ADC lookup). */
    private GoogleGenAiChatModel model(int maxRetries) {
        var props = new AiProperties(true, AiProperties.VERTEX, null, null, null, null, null, null, null,
                new AiProperties.Embedding(null, null, null, null, null, maxRetries, Duration.ofSeconds(10)),
                new AiProperties.Vertex(PROJECT, LOCATION, null, "http://127.0.0.1:" + server.getAddress().getPort(),
                        null));
        var credentials = GoogleCredentials.create(new AccessToken(TOKEN, Date.from(Instant.now().plusSeconds(3600))));
        var client = VertexAiConfiguration.client(props, new GoogleAccessTokenSource(credentials), 0.001);
        return GoogleGenAiChatModel.builder()
                .genAiClient(client)
                .options(GoogleGenAiChatOptions.builder().model(MODEL).temperature(0.2).build())
                .build();
    }

    @Test
    void plainAnswerParsesAndTheRequestIsAVertexCall() {
        replies.add(new Reply(200, TEXT_RESPONSE));

        var response = model(0).call(new Prompt("Which house has 24x7 water?"));

        assertThat(response.getResult().getOutput().getText()).startsWith("Blue gate in Indiranagar");
        assertThat(response.getMetadata().getModel()).isEqualTo(MODEL);
        assertThat(response.getMetadata().getUsage().getPromptTokens()).isEqualTo(412);
        assertThat(requestPaths).containsExactly(PATH);
        // OAuth bearer token from the credentials; never an API key on Vertex.
        assertThat(authorization.get()).isEqualTo("Bearer " + TOKEN);
        assertThat(apiKeyHeader.get()).isNull();
        assertThat(requestBodies.getFirst()).contains("\"contents\"").contains("Which house has 24x7 water?")
                .contains("\"temperature\"");
    }

    @Test
    void structuredOutputAsUsedByAskParses() {
        replies.add(new Reply(200, JSON_RESPONSE));

        var result = ChatClient.create(model(0)).prompt().user("Which house has 24x7 water?").call()
                .responseEntity(ModelAnswer.class);

        assertThat(result.entity()).isNotNull();
        assertThat(result.entity().citedHouseIds()).containsExactly("0b3f2c1e-5d6a-4f7b-9c8d-1e2f3a4b5c6d");
    }

    // What a provider safety block does on the server today (S4b-BL-232, docs/ai/ai-design.md 15; S4b-BL-233 declines a finish
    // reason that keeps text, see below; these two shapes are what is left). Shapes: ai.google.dev/api/generate-content, promptFeedback.blockReason
    // (no candidates) and a candidate finishReason SAFETY.

    static final String PROMPT_BLOCKED = """
            {
              "promptFeedback": {
                "blockReason": "SAFETY"
              },
              "usageMetadata": {
                "promptTokenCount": 9,
                "totalTokenCount": 9
              },
              "modelVersion": "gemini-3.5-flash",
              "responseId": "5fbRaOnZIdOq2PgP-L3P8Ag"
            }
            """;

    static final String ANSWER_BLOCKED = """
            {
              "candidates": [
                {
                  "finishReason": "SAFETY"
                }
              ],
              "usageMetadata": {
                "promptTokenCount": 412,
                "totalTokenCount": 412
              },
              "modelVersion": "gemini-3.5-flash",
              "responseId": "6fbRaPoaJeOq2PgP-L3P8Ag"
            }
            """;

    @Test
    void withoutTheAdvisorABlockedPromptFailsAndASafetyFinishComesBackEmptyAfterOneRequest() {
        var seen = new java.util.ArrayList<String>();
        for (var body : List.of(PROMPT_BLOCKED, ANSWER_BLOCKED)) {
            replies.clear();
            requestBodies.clear();
            replies.add(new Reply(200, body));

            String outcome;
            try {
                var result = ChatClient.create(model(0)).prompt().user("q").call().responseEntity(ModelAnswer.class);
                outcome = "returned entity=" + result.entity() + " text=" + result.response().getResult().getOutput().getText();
            } catch (RuntimeException e) {
                outcome = "threw " + e.getClass().getName() + " cause=" + app.doorprints.server.ai.ProviderErrors.cause(e);
            }
            seen.add(outcome + " requests=" + requestBodies.size());
        }
        // Order is the loop's: first PROMPT_BLOCKED (promptFeedback.blockReason SAFETY, no candidates), then ANSWER_BLOCKED
        // (candidate finishReason SAFETY). This pins what Spring AI does by itself, with no advisor (observed in CI), always
        // after one request. The prompt block is a NullPointerException without a classifiable cause. The candidate with no
        // content was a NoSuchElementException up to Spring AI 2.0.1 and a Jackson MismatchedInputException (cause "model") in
        // 2.0.2; since 2.1.1 it is NOT an exception: the call returns normally with an EMPTY text and a null entity. That empty
        // success is the reason SafetyBlockAdvisor must name the block itself, from the finish reason the generation keeps, and
        // not rely on Spring AI failing: the test below proves it with the production advisor. A change in Spring AI that
        // exposes the block reason of a blocked prompt (S4b-BL-233, docs/ai/ai-design.md 15.3) must change this test on purpose.
        assertThat(seen).as("observed outcomes").containsExactly(
                "threw java.lang.NullPointerException cause=null requests=1",
                "returned entity=null text= requests=1");
    }

    /**
     * Spring AI 2.1.1 returns a candidate with a SAFETY finish reason and no content as a normal, empty answer (the test
     * above). With the production advisor that block is still named, after exactly one request: {@link
     * app.doorprints.server.ai.SafetyBlockAdvisor} reads the finish reason of the generation, so the person gets the 422
     * "declined" and never an empty answer that looks like a success (an empty Ask answer would read as "no match", an
     * empty extraction as a blank draft).
     */
    @Test
    void aSafetyFinishWithNoContentIsDeclinedByTheAdvisorAfterOneRequestNeverAnEmptySuccess() {
        replies.add(new Reply(200, ANSWER_BLOCKED));
        var client = ChatClient.builder(model(0)).defaultAdvisors(new app.doorprints.server.ai.SafetyBlockAdvisor()).build();

        var thrown = catchThrowable(() -> client.prompt().user("q").call().responseEntity(ModelAnswer.class));

        assertThat(thrown).isInstanceOf(app.doorprints.server.ai.ProviderBlockedException.class);
        assertThat(ProviderErrors.isDeclined(thrown)).isTrue();
        assertThat(requestBodies).as("never asked again").hasSize(1);
    }

    /**
     * S4b-BL-233: a candidate withheld for a safety finish reason that still carries text (the shared vector "answer withheld:
     * PROHIBITED_CONTENT, even with partial text") reaches {@link app.doorprints.server.ai.SafetyBlockAdvisor} with its finish
     * reason and is declined. A candidate with no content at all (above) and a blocked prompt fail inside Spring AI before any
     * advisor sees them: the part of 15.3 that stays a generic 503, pinned by the test above.
     */
    @Test
    void aSafetyFinishThatKeepsPartialTextIsDeclinedAndOtherFinishReasonsAreNot() {
        for (var reason : List.of("PROHIBITED_CONTENT", "SAFETY", "BLOCKLIST", "SPII", "RECITATION")) {
            replies.clear();
            requestBodies.clear();
            replies.add(new Reply(200, JSON_RESPONSE.replace("\"finishReason\": \"STOP\"", "\"finishReason\": \"" + reason + "\"")));
            var client = ChatClient.builder(model(0)).defaultAdvisors(new app.doorprints.server.ai.SafetyBlockAdvisor()).build();
            var thrown = catchThrowable(() -> client.prompt().user("q").call().responseEntity(ModelAnswer.class));
            assertThat(thrown).as(reason).isInstanceOf(app.doorprints.server.ai.ProviderBlockedException.class);
            assertThat(requestBodies).as("never asked again").hasSize(1);
        }
        for (var reason : List.of("STOP", "MAX_TOKENS", "OTHER", "LANGUAGE")) {
            replies.clear();
            replies.add(new Reply(200, JSON_RESPONSE.replace("\"finishReason\": \"STOP\"", "\"finishReason\": \"" + reason + "\"")));
            var client = ChatClient.builder(model(0)).defaultAdvisors(new app.doorprints.server.ai.SafetyBlockAdvisor()).build();
            assertThat(client.prompt().user("q").call().responseEntity(ModelAnswer.class).entity()).as(reason).isNotNull();
        }
    }

    @Test
    void functionCallRoundTripSendsTheThoughtSignatureBack() {
        replies.add(new Reply(200, FUNCTION_CALL_RESPONSE));
        replies.add(new Reply(200, AFTER_TOOL_RESPONSE));
        var tools = new CountTools();

        var answer = ChatClient.create(model(0)).prompt().user("How many houses in Indiranagar?").tools(tools)
                .call().content();

        assertThat(answer).isEqualTo("You have 3 saved houses in Indiranagar.");
        assertThat(tools.locality.get()).isEqualTo("Indiranagar");
        assertThat(requestBodies).hasSize(2);
        assertThat(requestBodies.getFirst()).contains("functionDeclarations").contains("countHouses");
        // Gemini 3 rejects a follow-up turn whose functionCall part lacks its thought signature.
        assertThat(requestBodies.get(1)).contains("functionResponse").contains("countHouses")
                .contains(THOUGHT_SIGNATURE);
    }

    @Test
    void aResponseWithoutModelVersionIsReadAsAnAnswer() {
        // This was a canary (canaryMissingModelVersionBreaksSpringAi): GoogleGenAiChatModel up to 2.0.2 called
        // modelVersion().get(), so a Vertex response without modelVersion broke chat; the test was to flip on the day Spring AI
        // fixed that, and nothing in the app worked around it (Vertex always sends the field). Spring AI 2.1.1 reads the answer
        // without it, so the canary is now the regression pin: a response without modelVersion must stay readable.
        replies.add(new Reply(200, TEXT_RESPONSE.replace("\"modelVersion\": \"gemini-3.5-flash\",", "")));

        var response = model(0).call(new Prompt("q"));

        assertThat(response.getResult().getOutput().getText()).contains("Blue gate in Indiranagar");
        assertThat(requestBodies).hasSize(1);
    }

    @Test
    void resourceExhaustedIsRetriedBoundedThenClassifiedAsQuota() {
        replies.add(new Reply(429, RESOURCE_EXHAUSTED));
        replies.add(new Reply(429, RESOURCE_EXHAUSTED));

        var thrown = catchThrowable(() -> ChatClient.create(model(1)).prompt().user("q").call().content());

        assertThat(thrown).isNotNull();
        assertThat(requestBodies).hasSize(2); // AI_MAX_RETRIES=1 -> 2 attempts, never the SDK default of 5
        assertThat(rootApiException(thrown).code()).isEqualTo(429);
        assertThat(ProviderErrors.isQuotaExhausted(thrown)).isTrue();

        // What the app's clients and the eval harness see: 503 + code AI_QUOTA_EXHAUSTED + Retry-After.
        var response = AiExceptionHandlers.of(null).aiUnavailable(new AiUnavailableException("Answering failed", thrown));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("60");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getProperties()).containsEntry("code", AiExceptionHandler.QUOTA_EXHAUSTED_CODE);
    }

    @Test
    void permissionDeniedIsNotRetriedAndNotAQuotaError() {
        replies.add(new Reply(403, PERMISSION_DENIED));

        var thrown = catchThrowable(() -> model(2).call(new Prompt("q")));

        assertThat(thrown).isNotNull();
        assertThat(requestBodies).hasSize(1);
        assertThat(rootApiException(thrown).code()).isEqualTo(403);
        assertThat(ProviderErrors.isQuotaExhausted(thrown)).isFalse();
        var response = AiExceptionHandlers.of(handlerProps())
                .aiUnavailable(new AiUnavailableException("Answering failed", thrown));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getProperties()).doesNotContainKey("code");
        // Setup hint for the owner: IAM / API first, then the chat location; never the project id or provider text.
        assertThat((String) response.getBody().getProperties().get(AiExceptionHandler.SETUP_HINT_PROPERTY))
                .contains("roles/aiplatform.user").contains("GCP_LOCATION=global").contains(LOCATION)
                .doesNotContain(PROJECT).doesNotContain("aiplatform.endpoints.predict");
    }

    @Test
    void modelNotInLocationGivesAChatLocationHint() {
        replies.add(new Reply(404, MODEL_NOT_FOUND));

        var thrown = catchThrowable(() -> ChatClient.create(model(2)).prompt().user("q").call().content());

        assertThat(thrown).isNotNull();
        assertThat(requestBodies).hasSize(1); // 404 is not retried
        assertThat(rootApiException(thrown).code()).isEqualTo(404);
        assertThat(ProviderErrors.isQuotaExhausted(thrown)).isFalse();
        assertThat(ProviderErrors.httpFailure(thrown))
                .contains(new ProviderErrors.HttpFailure(ProviderErrors.Call.CHAT, 404));

        var response = AiExceptionHandlers.of(handlerProps())
                .aiUnavailable(new AiUnavailableException("Answering failed", thrown));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isNotNull();
        assertThat((String) response.getBody().getProperties().get(AiExceptionHandler.SETUP_HINT_PROPERTY))
                .contains("chat model").contains("location " + LOCATION).contains("GCP_LOCATION=global")
                .doesNotContain("AI_VERTEX_EMBEDDING_LOCATION").doesNotContain(PROJECT);

        // AI Studio setups (or a handler without settings) get no Vertex hint.
        var aiStudio = AiExceptionHandlers.of(AiProperties.defaults())
                .aiUnavailable(new AiUnavailableException("Answering failed", thrown));
        assertThat(aiStudio.getBody()).isNotNull();
        assertThat(aiStudio.getBody().getProperties()).doesNotContainKey(AiExceptionHandler.SETUP_HINT_PROPERTY);
    }

    /** The settings the exception handler sees in production with {@code AI_PROVIDER=vertex}. */
    private static AiProperties handlerProps() {
        return new AiProperties(true, AiProperties.VERTEX, null, null, null, null, null, null, null, null,
                new AiProperties.Vertex(PROJECT, LOCATION, null, null, null));
    }

    private static ApiException rootApiException(Throwable t) {
        for (var c = t; c != null; c = c.getCause()) {
            if (c instanceof ApiException a) return a;
        }
        throw new AssertionError("no google-genai ApiException in the cause chain of " + t);
    }

    /** Must be public: Spring AI invokes tool methods reflectively. */
    public static class CountTools {
        final AtomicReference<String> locality = new AtomicReference<>();

        @Tool(name = "countHouses", description = "Counts the saved houses in a locality")
        public int countHouses(@ToolParam(description = "Locality name") String locality) {
            this.locality.set(locality);
            return 3;
        }
    }
}
