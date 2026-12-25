package cn.m4gic7.baton.runner.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 只向单个轮次注入通知，独立验证事件归属和最终答复规则。 */
@Timeout(5)
class CodexTurnTest {
    private final ObjectMapper mapper = new ObjectMapper();

    /** 服务端已发出最终结果时立即释放未返回的中断回执，迟到的回执不能改写结果。 */
    @Test
    void completionCancelsOnlyTheOutstandingInterruptReceipt() throws Exception {
        var turn = new CodexTurn("thread", null);
        var signal = new CompletableFuture<Void>();
        var receipt = new CompletableFuture<JsonNode>();
        var sentTo = new CompletableFuture<String>();
        turn.started("current");
        turn.enableInterrupt(signal, id -> {
            sentTo.complete(id);
            return receipt;
        });
        assertTrue(signal.complete(null));
        assertEquals("current", sentTo.get(2, TimeUnit.SECONDS));
        turn.accept(completed());
        assertEquals("answer", turn.awaitReply().getText());
        assertThrows(CancellationException.class, () -> receipt.get(2, TimeUnit.SECONDS));
        assertFalse(receipt.complete(mapper.createObjectNode()));
    }

    /** 当完成通知早于启动响应时，即使业务线程还没取走结果也不能再发中断。 */
    @Test
    void earlyCompletionDisarmsTheStopSignal() throws Exception {
        var turn = new CodexTurn("thread", null);
        var signal = new CompletableFuture<Void>();
        turn.accept(completed());
        turn.started("current");
        turn.enableInterrupt(signal, id -> fail("不应向已结束的轮次发送中断"));
        assertFalse(signal.complete(null));
        assertEquals("answer", turn.awaitReply().getText());
    }

    /** 填满文本缓冲区，验证超限时报错，预留的结束信号仍能让消费者退出。 */
    @Test
    void laggingSubscriberHasBoundedStorageAndAnEndSignal() throws Exception {
        var turn = new CodexTurn("thread", delta -> {});
        turn.started("current");
        var message = delta("current", "x");
        for (int i = 0; i < CodexTurn.MAX_PENDING_DELTAS; i++) {
            turn.accept(message);
        }
        IOException overflow = assertThrows(IOException.class, () -> turn.accept(message));
        turn.fail(overflow);
        assertSame(overflow, assertThrows(IOException.class, turn::awaitReply));
    }

    /** 未订阅增量时，即使启动回执前出现大量文本也不占用提前事件缓存。 */
    @Test
    void unsubscribedDeltasDoNotFillTheEarlyBuffer() throws Exception {
        var turn = new CodexTurn("thread", null);
        for (int i = 0; i <= CodexTurn.MAX_EARLY_EVENTS; i++) {
            turn.accept(delta("current", "ignored"));
        }
        turn.started("current");
        turn.accept(completed());
        assertEquals("answer", turn.awaitReply().getText());
    }

    /** 同一轮结束后的迟到消息和断连都不能改写已经确认的结果。 */
    @Test
    void completionWinsOverLateDeltasAndDisconnect() throws Exception {
        var text = new ArrayList<String>();
        var turn = new CodexTurn("thread", text::add);
        turn.accept(delta("old", "previous"));
        turn.accept(delta("current", "before"));
        turn.started("current");
        turn.accept(delta("current", "after"));
        turn.accept(completed());
        turn.accept(delta("current", "late"));
        turn.fail(new IOException("connection closed"));
        assertEquals("answer", turn.awaitReply().getText());
        assertEquals(List.of("before", "after"), text);
    }

    /** 构造同一会话中任意轮次的增量通知。 */
    private JsonNode delta(String turnId, String text) {
        var frame = mapper.createObjectNode().put("method", "item/agentMessage/delta");
        frame.putObject("params").put("threadId", "thread").put("turnId", turnId).put("delta", text);
        return frame;
    }

    /** 模拟只在完成通知中携带最终答复，且答复后还有过程说明的情况。 */
    private JsonNode completed() {
        var frame = mapper.createObjectNode().put("method", "turn/completed");
        var items = frame.putObject("params").put("threadId", "thread").putObject("turn")
                .put("id", "current").put("status", "completed").putArray("items");
        items.addObject().put("type", "agentMessage").put("text", "answer");
        items.addObject().put("type", "agentMessage").put("text", "progress").put("phase", "commentary");
        return frame;
    }
}
