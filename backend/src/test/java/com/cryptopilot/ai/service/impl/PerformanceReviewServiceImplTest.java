package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.ai.dto.request.PerformanceReviewRequest;
import com.cryptopilot.ai.model.PerformanceReviewContent;
import com.cryptopilot.ai.model.PerformanceReviewTexts;
import com.cryptopilot.ai.model.ReviewPoint;
import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PerformanceReviewServiceImplTest {

    private static final Set<String> SENT = Set.of("TRADES", "EXPECTANCY_R", "LESSON_STOP_WIDENED_AMOUNT");

    @Test
    void D169_eachPointKeepsOnlyTheCodesSent_once_andAPointLeftWithNoneIsDropped() {
        PerformanceReviewContent written = new PerformanceReviewContent(
                "  Tóm tắt.  ",
                List.of(new ReviewPoint("Không có số liệu.", List.of("WIN_RATE"))),
                List.of(new ReviewPoint(
                        "Nới SL.", List.of("LESSON_STOP_WIDENED_AMOUNT", "LESSON_STOP_WIDENED_AMOUNT"))),
                List.of(
                        new ReviewPoint("Giữ SL.", List.of("MADE_UP", "EXPECTANCY_R")),
                        new ReviewPoint(" ", List.of("TRADES"))));

        PerformanceReviewContent kept = PerformanceReviewServiceImpl.grounded(written, SENT);

        assertThat(kept.summary()).isEqualTo("Tóm tắt.");
        assertThat(kept.strengths()).isEmpty();
        assertThat(kept.weaknesses())
                .containsExactly(new ReviewPoint("Nới SL.", List.of("LESSON_STOP_WIDENED_AMOUNT")));
        assertThat(kept.actions()).containsExactly(new ReviewPoint("Giữ SL.", List.of("EXPECTANCY_R")));
    }

    @Test
    void D169_aReviewWithNoGroundedAction_isRefused() {
        PerformanceReviewContent written = new PerformanceReviewContent(
                "Mua thêm.", List.of(), List.of(), List.of(new ReviewPoint("Mua BTC.", List.of("BTC_PRICE"))));

        assertThatThrownBy(() -> PerformanceReviewServiceImpl.grounded(written, SENT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void D173_bothLanguagesAreGrounded_andAReviewLackingOneIsRefused() {
        PerformanceReviewContent vi = new PerformanceReviewContent(
                "Tóm tắt.", List.of(), List.of(), List.of(new ReviewPoint("Giữ SL.", List.of("TRADES", "MADE_UP"))));
        PerformanceReviewContent en = new PerformanceReviewContent(
                "Summary.", List.of(), List.of(), List.of(new ReviewPoint("Keep the SL.", List.of("TRADES"))));

        PerformanceReviewTexts kept = PerformanceReviewServiceImpl.grounded(new PerformanceReviewTexts(vi, en), SENT);

        assertThat(kept.in("vi").orElseThrow().actions())
                .containsExactly(new ReviewPoint("Giữ SL.", List.of("TRADES")));
        assertThat(kept.in("en").orElseThrow().summary()).isEqualTo("Summary.");
        assertThatThrownBy(() -> PerformanceReviewServiceImpl.grounded(new PerformanceReviewTexts(vi, null), SENT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void D173_aRowWrittenBeforeT165_hasOnlyItsOwnLanguage() {
        PerformanceReviewContent vi = new PerformanceReviewContent("Tóm tắt.", List.of(), List.of(), List.of());

        PerformanceReviewTexts old = new PerformanceReviewTexts(vi, null);

        assertThat(old.in("vi")).contains(vi);
        assertThat(old.in("en")).isEmpty();
    }

    @Test
    void D169_atMostThreePointsAreKept() {
        ReviewPoint point = new ReviewPoint("Giữ SL.", List.of("TRADES"));
        PerformanceReviewContent written =
                new PerformanceReviewContent("Tóm tắt.", List.of(), List.of(), List.of(point, point, point, point));

        assertThat(PerformanceReviewServiceImpl.grounded(written, SENT).actions())
                .hasSize(3);
    }

    @Test
    void D169_theFilterKey_spellsTheDefaultsOut_soEqualFiltersShareOneReview() {
        UUID pair = UUID.randomUUID();
        String defaults = PerformanceReviewServiceImpl.filterKey(
                new PerformanceReviewRequest(null, null, null, null, null, null, null));
        String explicit = PerformanceReviewServiceImpl.filterKey(new PerformanceReviewRequest(
                null, null, PerformanceMarket.ALL, PerformanceSource.SIMULATED, null, null, "en"));
        String narrowed = PerformanceReviewServiceImpl.filterKey(
                new PerformanceReviewRequest(LocalDate.of(2026, 11, 1), null, null, null, pair, null, null));

        assertThat(defaults).isEqualTo(explicit);
        assertThat(narrowed).contains("from=2026-11-01", "pair=" + pair).isNotEqualTo(defaults);
        assertThat(narrowed.length()).isLessThan(255);
    }
}
