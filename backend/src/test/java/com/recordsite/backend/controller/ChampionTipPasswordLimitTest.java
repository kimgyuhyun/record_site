package com.recordsite.backend.controller;

import com.recordsite.backend.entity.ChampionTip;
import com.recordsite.backend.repository.ChampionTipRepository;
import com.recordsite.backend.support.TipPasswordEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 팁 수정·삭제의 비밀번호 시도 제한을 요청부터 실제 Redis·MySQL 까지 이어서 본다.
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ChampionTipPasswordLimitTest {

    private static final int TEST_CHAMPION_ID = 999998; // 실제 챔피언과 겹치지 않는 값
    private static final int LIMIT = 10;
    private static final String PASSWORD = "right-pw";
    private static final String WRONG = "wrong-pw";
    private static final String IP = "203.0.113.10";
    private static final String OTHER_IP = "203.0.113.20";

    @Autowired MockMvc mockMvc;
    @Autowired ChampionTipRepository tips;
    @MockitoSpyBean StringRedisTemplate redis;
    @MockitoSpyBean TipPasswordEncoder encoder;

    private final List<Long> createdTipIds = new ArrayList<>();
    private Long tipId;

    @BeforeEach
    void createTip() {
        tipId = saveTip();
    }

    @AfterEach
    void cleanUp() {
        for (Long id : createdTipIds) {
            redis.delete(attemptKeys(id));
            tips.deleteById(id);
        }
    }

    @Test
    @DisplayName("10번까지는 비밀번호 불일치, 11번째는 비교 없이 429 와 안내 문구를 준다")
    void blocksEleventhAttempt(CapturedOutput output) throws Exception {
        failTimes(LIMIT, tipId, IP);
        clearInvocations(encoder);

        mockMvc.perform(edit(tipId, WRONG, IP))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("TIP_PASSWORD_ATTEMPTS_EXCEEDED"))
                .andExpect(jsonPath("$.message").value(
                        "비밀번호를 여러 번 잘못 입력했습니다. 최대 1시간 뒤에 다시 시도해 주세요."));

        verify(encoder, never()).matches(anyString(), anyString());
        assertThat(output.getOut().lines().filter(line -> line.contains("WARN") && line.contains("tipId=" + tipId)))
                .hasSize(1);
        assertThat(output.getOut()).doesNotContain(IP, WRONG);
    }

    @Test
    @DisplayName("한도를 넘으면 맞는 비밀번호로도 수정·삭제되지 않는다")
    void blocksCorrectPasswordOverLimit() throws Exception {
        failTimes(LIMIT, tipId, IP);

        mockMvc.perform(edit(tipId, PASSWORD, IP)).andExpect(status().isTooManyRequests());
        mockMvc.perform(remove(tipId, PASSWORD, IP)).andExpect(status().isTooManyRequests());

        assertThat(tips.findById(tipId)).get().extracting(ChampionTip::getContent).isEqualTo("원래 내용");
    }

    @Test
    @DisplayName("다른 요청자와 다른 글은 영향받지 않는다")
    void countsPerTipAndActor() throws Exception {
        Long otherTipId = saveTip();
        failTimes(LIMIT, tipId, IP);
        mockMvc.perform(edit(tipId, PASSWORD, IP)).andExpect(status().isTooManyRequests());

        mockMvc.perform(edit(otherTipId, PASSWORD, IP)).andExpect(status().isOk());
        mockMvc.perform(edit(tipId, PASSWORD, OTHER_IP))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("고친 내용"));
        mockMvc.perform(remove(tipId, PASSWORD, OTHER_IP)).andExpect(status().isOk());
        assertThat(tips.existsById(tipId)).isFalse();
    }

    @Test
    @DisplayName("수정과 삭제가 같은 횟수를 나눠 쓴다")
    void editAndDeleteShareCount() throws Exception {
        for (int i = 0; i < LIMIT / 2; i++) {
            mockMvc.perform(edit(tipId, WRONG, IP)).andExpect(status().isForbidden());
            mockMvc.perform(remove(tipId, WRONG, IP)).andExpect(status().isForbidden());
        }

        mockMvc.perform(edit(tipId, WRONG, IP)).andExpect(status().isTooManyRequests());
        mockMvc.perform(remove(tipId, WRONG, IP)).andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("맞힌 시도는 실패로 남지 않고 앞선 실패만 남는다")
    void successIsNotCounted() throws Exception {
        for (int i = 0; i < LIMIT + 2; i++) {
            mockMvc.perform(edit(tipId, PASSWORD, IP)).andExpect(status().isOk());
        }
        assertThat(attemptKeys(tipId)).isEmpty();

        failTimes(LIMIT - 1, tipId, IP);
        mockMvc.perform(edit(tipId, PASSWORD, IP)).andExpect(status().isOk());
        mockMvc.perform(edit(tipId, WRONG, IP)).andExpect(status().isForbidden());
        mockMvc.perform(edit(tipId, WRONG, IP)).andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("동시에 30번 요청해도 비밀번호 비교는 10번을 넘지 않는다")
    void concurrentAttemptsStayWithinLimit() throws Exception {
        int count = 30;
        CyclicBarrier start = new CyclicBarrier(count);
        List<Integer> statuses = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(count)) {
            List<Future<Integer>> replies = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                replies.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return mockMvc.perform(edit(tipId, WRONG, IP)).andReturn().getResponse().getStatus();
                }));
            }
            for (Future<Integer> reply : replies) {
                statuses.add(reply.get(30, TimeUnit.SECONDS));
            }
        }

        verify(encoder, atMost(LIMIT)).matches(anyString(), anyString());
        assertThat(Collections.frequency(statuses, 403)).isEqualTo(LIMIT);
        assertThat(Collections.frequency(statuses, 429)).isEqualTo(count - LIMIT);
        assertThat(attemptKeys(tipId)).singleElement()
                .satisfies(key -> assertThat(redis.getExpire(key)).isPositive());
    }

    @Test
    @DisplayName("없는 글에 대한 요청은 404 이고 횟수를 남기지 않는다")
    void missingTipLeavesNoCount() throws Exception {
        tips.deleteById(tipId);

        mockMvc.perform(edit(tipId, WRONG, IP)).andExpect(status().isNotFound());
        mockMvc.perform(remove(tipId, WRONG, IP)).andExpect(status().isNotFound());

        assertThat(attemptKeys(tipId)).isEmpty();
    }

    @Test
    @DisplayName("Redis 명령은 DB 트랜잭션 밖에서 실행한다")
    void redisRunsOutsideTransaction() throws Exception {
        List<Boolean> inTransaction = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        mockMvc.perform(edit(tipId, PASSWORD, IP)).andExpect(status().isOk());
        mockMvc.perform(remove(tipId, PASSWORD, IP)).andExpect(status().isOk());

        assertThat(inTransaction).hasSize(4).containsOnly(false); // 요청마다 세기와 되돌리기
    }

    private void failTimes(int times, Long id, String ip) throws Exception {
        for (int i = 0; i < times; i++) {
            mockMvc.perform(edit(id, WRONG, ip))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("TIP_PASSWORD_MISMATCH"));
        }
    }

    private MockHttpServletRequestBuilder edit(Long id, String password, String ip) {
        return put("/api/champion-tips/{id}", id).header("X-Real-IP", ip)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"%s\",\"content\":\"고친 내용\"}".formatted(password));
    }

    private MockHttpServletRequestBuilder remove(Long id, String password, String ip) {
        return delete("/api/champion-tips/{id}", id).header("X-Real-IP", ip)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"%s\"}".formatted(password));
    }

    private Set<String> attemptKeys(Long id) {
        return redis.keys("tip:password-attempts:" + id + ":*");
    }

    private Long saveTip() {
        Long id = tips.save(ChampionTip.of(TEST_CHAMPION_ID, "시도 제한", "원래 내용", "16.12", "한국어",
                encoder.encode(PASSWORD))).getId();
        createdTipIds.add(id);
        return id;
    }
}
