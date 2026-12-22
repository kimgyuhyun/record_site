package com.recordsite.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

// 빈 목록은 언랭을 뜻하므로, 본문이 없는 응답과 구분되어야 한다.
class RiotLeagueClientTest {

    RiotLeagueClient client;
    MockRestServiceServer riot;

    @BeforeEach
    void prepare() {
        RestTemplate restTemplate = new RestTemplate();
        riot = MockRestServiceServer.createServer(restTemplate);
        client = new RiotLeagueClient(restTemplate);
        ReflectionTestUtils.setField(client, "apiKey", "dummy");
        ReflectionTestUtils.setField(client, "baseUrl", "http://riot.test");
        ReflectionTestUtils.setField(client, "leagueEntriesByPuuidPath", "/entries/{puuid}");
    }

    @Test
    @DisplayName("본문이 null이거나 비어 있으면 언랭이 아니라 실패로 본다")
    void missingBodyIsFailure() {
        for (String body : new String[]{"null", ""}) {
            riot.reset();
            riot.expect(anything()).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
            assertThatThrownBy(() -> client.getLeagueEntriesByPuuid("puuid-1"))
                    .as("본문 '%s'", body).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("빈 배열은 언랭으로 보고 빈 목록을 돌려준다")
    void emptyArrayIsUnranked() {
        riot.expect(anything()).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        assertThat(client.getLeagueEntriesByPuuid("puuid-1")).isEmpty();
    }
}
