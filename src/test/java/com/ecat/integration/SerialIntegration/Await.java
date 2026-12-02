package com.ecat.integration.SerialIntegration;

import static org.junit.Assert.fail;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 测试域唯一的条件等待 / 真实时间窗工具（本仓各测试类原各持一份 awaitTrue 拷贝，收拢
 * 到此单一实现）。「验证事件已发生」的等待一律走条件轮询（awaitCondition/awaitTrue）；
 * 契约本质是墙钟量的等待（负载节拍、采样窗、负向安静窗）一律走本类的命名 helper，
 * 源码中不允许散落裸 {@code Thread.sleep}。
 *
 * @author coffee
 */
public final class Await {

    private Await() {
    }

    /**
     * 条件有界等待（5ms 步进轮询），命中即返回 true、超时返回 false（不 fail）——供
     * 需要自定义失败消息 / 超时分支语义的调用方使用。
     */
    public static boolean awaitCondition(String what, BooleanSupplier condition, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                return condition.getAsBoolean();   // 到点最后一查：不漏刚落地的事件
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while awaiting: " + what);
            }
        }
        return true;
    }

    /**
     * 条件有界等待（5ms 步进轮询，超时 fail）——「等某事件已发生」的标准形态。
     */
    public static void awaitTrue(String what, BooleanSupplier condition, long timeoutMs) {
        if (!awaitCondition(what, condition, timeoutMs)) {
            fail("condition not met within " + timeoutMs + "ms: " + what);
        }
    }

    /**
     * 安静窗断言：窗内 condition 任何一次为真即 fail（反证「无后台动作」的唯一确定性形态
     * ——窗长须覆盖被证机制的重试节拍），窗满静默即过。合法的真实时间负向窗。
     */
    public static void awaitQuiet(String what, BooleanSupplier violation, long quietWindowMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(quietWindowMs);
        while (System.nanoTime() < deadline) {
            if (violation.getAsBoolean()) {
                fail("violation observed within quiet window: " + what);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted during quiet window: " + what);
            }
        }
    }

    /**
     * 刻意的真实时间墙钟（负载节拍 / 采样窗）：所测契约的本质就是墙钟量（如持续吞吐率、
     * N 秒空闲 CPU 预算），不是在等某个异步事件——此类等待没有条件谓词可轮询，保留真实
     * 时间是契约本体；调用点必须以 what 说明窗口测的是什么。
     */
    public static void realTimeWindow(String what, long windowMs) {
        try {
            Thread.sleep(windowMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted during real-time window: " + what);
        }
    }
}
