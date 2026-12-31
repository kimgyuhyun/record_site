package com.recordsite.backend.controller;

import com.recordsite.backend.exception.InvalidTipRequestException;
import com.recordsite.backend.repository.ChampionTipInteractionRepository;
import com.recordsite.backend.repository.ChampionTipRepository;
import com.recordsite.backend.dto.ChampionTipCreateRequest;
import com.recordsite.backend.service.ChampionTipService;
import com.recordsite.backend.service.TipPasswordAttemptLimiter;
import com.recordsite.backend.support.TipActorKeyResolver;
import com.recordsite.backend.support.TipPasswordEncoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ChampionTipController.class)
class ChampionTipControllerTest {

    @Autowired MockMvc mockMvc;
    @MockitoBean ChampionTipService service;
    @MockitoBean TipActorKeyResolver actorKeyResolver;

    @Test
    @DisplayName("언어가 20자를 넘으면 저장하지 않고 400과 안내 문구를 반환한다")
    void rejectsLongLanguage() throws Exception {
        create("가".repeat(21))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("언어는 20자 이내여야 합니다."));
        verify(service, never()).createTip(any());
    }

    @Test
    @DisplayName("언어가 20자면 받는다")
    void acceptsMaxLengthLanguage() throws Exception {
        create("가".repeat(20)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("서비스도 저장 전에 언어 길이를 검증한다")
    void serviceRejectsLongLanguage() {
        ChampionTipService real = new ChampionTipService(
                mock(ChampionTipRepository.class), mock(ChampionTipInteractionRepository.class), new TipPasswordEncoder(),
                mock(TipPasswordAttemptLimiter.class), mock(TransactionTemplate.class));

        assertThatThrownBy(() -> real.createTip(
                new ChampionTipCreateRequest(1, "nick", "content", "1234", "a".repeat(21))))
                .isInstanceOf(InvalidTipRequestException.class)
                .hasMessage("언어는 20자 이내여야 합니다.");
    }

    private ResultActions create(String language) throws Exception {
        return mockMvc.perform(post("/api/champion-tips").contentType(MediaType.APPLICATION_JSON).content("""
                {"championId":1,"nickname":"nick","content":"content","password":"1234","language":"%s"}
                """.formatted(language)));
    }
}
