package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 护栏单测：只管次数与重复，不管权限、不管语义前提。
 */
class ToolCallGuardTest {

    private static final long TURN = 1_700_000_000_000L;

    private static final String SEARCH = "knowledge_search";

    private static final String PREPARE = "library_prepare_reserve";

    private static final String CONFIRM = "library_confirm_action";

    private static final String SEAT = "library_seat_overview";

    private ToolCallGuard guard;

    @BeforeEach
    void setUp() {
        guard = new ToolCallGuard();
    }

    private static Map<String, Object> context(String owner, Long turnId) {
        Map<String, Object> ctx = new HashMap<>();
        if (owner != null) {
            ctx.put(ToolSession.CONTEXT_OWNER_ID, owner);
        }
        if (turnId != null) {
            ctx.put(ToolSession.CONTEXT_TURN_ID, turnId);
        }
        return ctx;
    }

    private static Map<String, Object> turn(String owner) {
        return context(owner, TURN);
    }

    @Test
    void firstCallIsAllowed() {
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"图书馆几点开门\"}")).isNull();
        assertThat(guard.usedCount("device-a#" + TURN, SEARCH)).isEqualTo(1);
    }

    @Test
    void searchQuotaBlocksTheSecondCall() {
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"图书馆几点开门\"}")).isNull();

        String reject = guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"图书馆周末开放时间\"}");

        assertThat(reject).as("检索类配额 1，第二次必须拦").isNotNull();
        assertThat(reject).contains("达到上限").contains(SEARCH);
        assertThat(guard.usedCount("device-a#" + TURN, SEARCH)).isEqualTo(1);
    }

    @Test
    void prepareAllowsThreeThenBlocksTheFourth() {
        for (int i = 1; i <= 3; i++) {
            assertThat(guard.rejectReason(turn("device-a"), PREPARE, "{\"slot\":" + i + "}"))
                    .as("第 %s 次应放行", i).isNull();
        }

        assertThat(guard.rejectReason(turn("device-a"), PREPARE, "{\"slot\":4}"))
                .as("第 4 次必须拦").isNotNull();
        assertThat(guard.usedCount("device-a#" + TURN, PREPARE)).isEqualTo(3);
    }

    @Test
    void confirmIsNeverBlocked() {
        for (int i = 1; i <= 10; i++) {
            assertThat(guard.rejectReason(turn("device-a"), CONFIRM, "{\"action\":\"reserve\",\"n\":" + i + "}"))
                    .as("落库工具第 %s 次也不能拦", i).isNull();
        }
    }

    @Test
    void whitespaceAndFieldOrderAreTreatedAsDuplicate() {
        // 查询类配额 3，用重复判定而不是配额来拦
        assertThat(guard.rejectReason(turn("device-a"), SEAT, "{\"area\":\"A\",\"day\":1}")).isNull();

        String sameOrderOtherSpace = guard.rejectReason(turn("device-a"), SEAT, "{ \"area\" : \"A\" , \"day\" : 1 }");
        assertThat(sameOrderOtherSpace).as("空格差异算同一调用").contains("相同参数");

        String reordered = guard.rejectReason(turn("device-a"), SEAT, "{\"day\":1,\"area\":\"A\"}");
        assertThat(reordered).as("字段顺序不同也算同一调用").contains("相同参数");

        assertThat(guard.usedCount("device-a#" + TURN, SEAT)).as("被拦的两次不计数").isEqualTo(1);
    }

    @Test
    void missingOwnerOrTurnIdPassesThrough() {
        assertThat(guard.rejectReason(context(null, TURN), SEARCH, "{}")).isNull();
        assertThat(guard.rejectReason(context("device-a", null), SEARCH, "{}")).isNull();
        assertThat(guard.rejectReason(Map.of(), SEARCH, "{}")).isNull();
    }

    @Test
    void quotasAreIndependentPerToolAndPerTurn() {
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"开门时间\"}")).isNull();
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"借书证\"}"))
                .as("检索额度用完").isNotNull();

        assertThat(guard.rejectReason(turn("device-a"), SEAT, "{}"))
                .as("检索用掉不影响图书馆查询").isNull();

        assertThat(guard.rejectReason(context("device-a", TURN + 1), SEARCH, "{\"query\":\"开门时间\"}"))
                .as("下一轮额度重置").isNull();

        assertThat(guard.rejectReason(turn("device-b"), SEARCH, "{\"query\":\"开门时间\"}"))
                .as("另一个 owner 不共享额度").isNull();
    }

    @Test
    void refundGivesBackTheQuotaAndAllowsSameArgsRetry() {
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"Rust 所有权\"}")).isNull();
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"Rust 借用\"}"))
                .as("检索类配额 1，第二次拦").isNotNull();

        // 被工具自己的语义门拒掉 → 退还这次占位（含同参数指纹）
        guard.refund(turn("device-a"), SEARCH);

        assertThat(guard.usedCount("device-a#" + TURN, SEARCH)).isZero();
        assertThat(guard.rejectReason(turn("device-a"), SEARCH, "{\"query\":\"Rust 所有权\"}"))
                .as("退款后同参数重试必须放行").isNull();
        assertThat(guard.usedCount("device-a#" + TURN, SEARCH)).isEqualTo(1);
    }
}
