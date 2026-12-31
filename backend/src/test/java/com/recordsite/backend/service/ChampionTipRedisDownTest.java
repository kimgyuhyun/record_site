package com.recordsite.backend.service;

import com.recordsite.backend.dto.ChampionTipUpdateRequest;
import com.recordsite.backend.entity.ChampionTip;
import com.recordsite.backend.exception.TipPasswordMismatchException;
import com.recordsite.backend.repository.ChampionTipInteractionRepository;
import com.recordsite.backend.repository.ChampionTipRepository;
import com.recordsite.backend.support.TipPasswordEncoder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 1번 포트에는 Redis 가 없다. 시도 횟수를 세지 못해도 비밀번호 확인과 수정·삭제는 되는지 본다.
@DataRedisTest(properties = {"spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1"})
@Import({TipPasswordAttemptLimiter.class, TipPasswordEncoder.class})
@ExtendWith(OutputCaptureExtension.class)
class ChampionTipRedisDownTest {

    private static final Long TIP_ID = 7L;
    private static final String ACTOR_KEY = "actor-key";

    @Autowired TipPasswordAttemptLimiter limiter;
    @Autowired TipPasswordEncoder encoder;
    @MockitoBean ChampionTipRepository tips;

    private ChampionTipService service;

    @BeforeEach
    void prepare() {
        when(tips.findById(TIP_ID)).thenReturn(Optional.of(ChampionTip.of(
                1, "닉네임", "원래 내용", "16.12", "한국어", encoder.encode("right-pw"))));
        service = new ChampionTipService(tips, mock(ChampionTipInteractionRepository.class), encoder, limiter,
                new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }

    @Test
    @DisplayName("비밀번호가 맞으면 수정·삭제되고 경고 로그를 남긴다")
    void editsAndDeletes(CapturedOutput output) {
        assertThat(service.updateTip(TIP_ID, new ChampionTipUpdateRequest("right-pw", "고친 내용"), ACTOR_KEY).content())
                .isEqualTo("고친 내용");
        service.deleteTip(TIP_ID, "right-pw", ACTOR_KEY);

        verify(tips).deleteById(TIP_ID);
        assertThat(output.getOut().lines().filter(line -> line.contains("WARN") && line.contains("tipId=" + TIP_ID)))
                .hasSize(2);
        assertThat(output.getOut()).doesNotContain(ACTOR_KEY, "right-pw");
    }

    @Test
    @DisplayName("비밀번호가 틀리면 그대로 거절한다")
    void stillRejectsWrongPassword() {
        assertThatThrownBy(() -> service.deleteTip(TIP_ID, "wrong-pw", ACTOR_KEY))
                .isInstanceOf(TipPasswordMismatchException.class);
    }
}
