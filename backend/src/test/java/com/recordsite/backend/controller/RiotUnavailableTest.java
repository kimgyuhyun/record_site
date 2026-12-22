package com.recordsite.backend.controller;

import com.recordsite.backend.dto.RiotAccountResponse;
import com.recordsite.backend.service.SummonerService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 실제 HTTP 연결로 실패를 만들어, RestTemplate 이 던지는 예외가 그대로 처리기에 닿게 한다.
@WebMvcTest(SummonerController.class)
class RiotUnavailableTest {

    @Autowired MockMvc mockMvc;
    @MockitoBean SummonerService summonerService;

    private HttpServer server;
    private RestTemplate riot;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1_000);
        factory.setReadTimeout(300);
        riot = new RestTemplate(factory);
        when(summonerService.findSummonerByRiotId(anyString(), anyString())).thenAnswer(call -> {
            riot.getForObject("http://127.0.0.1:" + server.getAddress().getPort() + "/", RiotAccountResponse.class);
            return null;
        });
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("Riot이 5xx를 주면 503으로 응답한다")
    void riotServerError() throws Exception {
        for (int status : new int[]{500, 502, 503, 504}) {
            respond("/", status, "");
            expectUnavailable();
            server.removeContext("/");
        }
    }

    @Test
    @DisplayName("Riot에 연결하지 못하면 503으로 응답한다")
    void connectionRefused() throws Exception {
        server.stop(0);
        expectUnavailable();
    }

    @Test
    @DisplayName("Riot 응답이 시간 안에 시작되지 않으면 503으로 응답한다")
    void readTimeout() throws Exception {
        server.createContext("/", exchange -> { }); // 응답을 보내지 않는다
        expectUnavailable();
    }

    @Test
    @DisplayName("Riot 응답이 본문 중간에 멈춰도 503으로 응답한다")
    void timeoutInsideBody() throws Exception {
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"puuid\":".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        });
        expectUnavailable();
    }

    @Test
    @DisplayName("Riot의 4xx와 응답 해석 오류는 503으로 가리지 않는다")
    void otherFailuresAreNotHidden() {
        for (int status : new int[]{400, 403, 404}) {
            respond("/", status, "");
            assertThatThrownBy(this::search).hasRootCauseInstanceOf(HttpClientErrorException.class);
            server.removeContext("/");
        }
        respond("/", 200, "[1, 2]"); // 기대한 형식이 아닌 본문
        assertThatThrownBy(this::search).hasCauseInstanceOf(RestClientException.class);
    }

    private void respond(String path, int status, String body) {
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private void search() throws Exception {
        mockMvc.perform(get("/api/summoners").param("name", "ahri"));
    }

    private void expectUnavailable() throws Exception {
        mockMvc.perform(get("/api/summoners").param("name", "ahri"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RIOT_API_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Riot 서버가 응답하지 않습니다. 잠시 후 다시 시도해 주세요."));
    }
}
