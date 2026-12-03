package vn.rikkei.libra;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class AiRecommendationTest {

    private static HttpServer fakeLlmServer;
    private static final ObjectMapper OM = new ObjectMapper();
    private static final Queue<FakeResponse> RESPONSE_QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger CALL_COUNT = new AtomicInteger();
    private static volatile String lastAuthHeader;
    private static volatile JsonNode lastRequestBody;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) throws Exception {
        fakeLlmServer = HttpServer.create(new InetSocketAddress(0), 0);
        fakeLlmServer.setExecutor(Executors.newCachedThreadPool());
        fakeLlmServer.createContext("/chat/completions", exchange -> {
            CALL_COUNT.incrementAndGet();
            lastAuthHeader = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            lastRequestBody = OM.readTree(new String(reqBytes, StandardCharsets.UTF_8));

            FakeResponse next = RESPONSE_QUEUE.poll();
            if (next == null) {
                next = new FakeResponse(200, "{\"recommendations\":[]}", 0);
            }
            if (next.delayMs() > 0) {
                try {
                    Thread.sleep(next.delayMs());
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }

            byte[] bodyBytes;
            if (next.status() == 200) {
                String payload = OM.writeValueAsString(Map.of(
                        "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", next.content())))
                ));
                bodyBytes = payload.getBytes(StandardCharsets.UTF_8);
            } else {
                bodyBytes = next.content().getBytes(StandardCharsets.UTF_8);
            }

            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(next.status(), bodyBytes.length);
            exchange.getResponseBody().write(bodyBytes);
            exchange.close();
        });
        fakeLlmServer.start();

        registry.add("llm.base-url", () -> "http://localhost:" + fakeLlmServer.getAddress().getPort());
        registry.add("llm.api-key", () -> "test-secret-key");
        registry.add("llm.model", () -> "test-model");
        registry.add("llm.timeout-seconds", () -> "1");
    }

    @AfterAll
    static void stopServer() {
        if (fakeLlmServer != null) {
            fakeLlmServer.stop(0);
        }
    }

    @BeforeEach
    void resetFakeState() {
        RESPONSE_QUEUE.clear();
        CALL_COUNT.set(0);
        lastAuthHeader = null;
        lastRequestBody = null;
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void recommendValidatesFilterDuplicatesHallucinationsAndSendsProperLlmRequest() throws Exception {
        RESPONSE_QUEUE.add(new FakeResponse(200, """
                {"recommendations": [
                  {"bookId": 99999, "reason": "ID bịa"},
                  {"bookId": 6, "reason": "Hết bản"},
                  {"bookId": 2, "reason": "Truyện trinh thám kinh điển"},
                  {"bookId": 2, "reason": "Trùng lặp"},
                  {"bookId": 1, "reason": "Tiểu thuyết nhẹ nhàng"},
                  {"bookId": 8, "reason": "Vượt limit"}
                ]}
                """, 0));

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"  Tôi thích trinh thám  \",\"limit\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query").value("Tôi thích trinh thám"))
                .andExpect(jsonPath("$.model").value("test-model"))
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andExpect(jsonPath("$.items[0].bookId").value(2))
                .andExpect(jsonPath("$.items[0].title").value("Sherlock Holmes Toàn Tập"))
                .andExpect(jsonPath("$.items[0].author").value("Arthur Conan Doyle"))
                .andExpect(jsonPath("$.items[0].reason").value("Truyện trinh thám kinh điển"))
                .andExpect(jsonPath("$.items[1].bookId").value(1));

        assertEquals(1, CALL_COUNT.get());
        assertEquals("Bearer test-secret-key", lastAuthHeader);
        assertEquals("test-model", lastRequestBody.path("model").asText());
        assertEquals(2, lastRequestBody.path("messages").size());
        assertEquals("system", lastRequestBody.path("messages").get(0).path("role").asText());
        assertEquals("user", lastRequestBody.path("messages").get(1).path("role").asText());
        assertEquals("Tôi thích trinh thám", lastRequestBody.path("messages").get(1).path("content").asText());

        String systemPrompt = lastRequestBody.path("messages").get(0).path("content").asText();
        assertTrue(systemPrompt.contains("Sherlock Holmes Toàn Tập"));
        assertFalse(systemPrompt.contains("Án Mạng Trên Chuyến Tàu Tốc Hành"));
        assertFalse(systemPrompt.contains("Tôi thích trinh thám"));
    }

    @Test
    void parsesMarkdownWrappedJsonAndRetriesOnceOnBadOutput() throws Exception {
        RESPONSE_QUEUE.add(new FakeResponse(200, "Đây là gợi ý không phải JSON", 0));
        RESPONSE_QUEUE.add(new FakeResponse(200, """
                Dưới đây là kết quả:
                ```json
                {"recommendations": [{"bookId": 3, "reason": "Khoa học phổ thông dễ hiểu"}]}
                ```
                Chúc bạn đọc vui!
                """, 0));

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Sách khoa học\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].bookId").value(3))
                .andExpect(jsonPath("$.items[0].title").value("Lược Sử Thời Gian"));

        assertEquals(2, CALL_COUNT.get());
    }

    @Test
    void returns502AfterSecondInvalidJsonOutput() throws Exception {
        RESPONSE_QUEUE.add(new FakeResponse(200, "invalid-1", 0));
        RESPONSE_QUEUE.add(new FakeResponse(200, "{\"wrong\": []}", 0));

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Gợi ý sách\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"));

        assertEquals(2, CALL_COUNT.get());
    }

    @Test
    void returns503WhenLlmFailsOrTimesOutWithoutLeakingKey() throws Exception {
        RESPONSE_QUEUE.add(new FakeResponse(500, "{\"error\":\"upstream fail\"}", 0));

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Gợi ý sách\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"))
                .andExpect(jsonPath("$.message", not(containsString("test-secret-key"))));

        RESPONSE_QUEUE.add(new FakeResponse(200, "{\"recommendations\":[]}", 2200));

        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Gợi ý sách\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));
    }

    @Test
    void invalidRequestReturns400AndDoesNotCallLlm() throws Exception {
        mvc.perform(post("/api/ai/recommendations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"   \",\"limit\":6}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details", hasSize(2)));

        assertEquals(0, CALL_COUNT.get());
    }

    private record FakeResponse(int status, String content, long delayMs) {
    }
}
