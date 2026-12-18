package com.ecat.integration.SerialIntegration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * 口级读取模式契约（bugs/bug-record-20261204-142156，Windows 现场：对端断线恢复后
 * Modbus RTU 设备永久无法采集）。
 *
 * <p>问题形态：Modbus 直持 InputStream/OutputStream 期间经 {@code pauseEventAdapter()} 停掉
 * 推模型读线程以独占内核 RX；wedge recovery 走 close+reopen，{@code openPortNow} <b>无条件</b>
 * 拉起读线程——复活的读线程与 modbus4j 的 InputStreamListener 无仲裁抢字节，应答被吞，
 * 对端恢复后永远超时，再次强拆、再次复活，自维持死循环（只有重启 core 能恢复）。
 *
 * <p>修复契约：读取模式是口级持久状态（跨 fd 生命周期），pause 后任何 reopen 入口
 * （wedge recovery / drain-reopen / reconfigure-rebuild / 写前 auto-reopen——identity 仅是日志
 * 标识，调用方无法也不该判断该不该起读线程）都不得重新拉起读线程，直到 resume。
 *
 * <p>注册即独占形态（声明驱动）：读模式可经 {@link SerialInfo} 注册声明
 * （{@link ReadMode#STREAM_EXCLUSIVE}）——构造期定型，声明什么模式就是什么模式：
 * openPortNow 的守卫决策为不起读线程（生产分支打 [RX-SKIPPED]，读者 A 从头不存在），
 * pause/resume 对声明独占口为无操作（无读线程可停/可起，直持方 open/destroy 的调用
 * 保持幂等保险）。真口全链契约见 SerialSourcePortExclusivePtyTest。
 *
 * <p>判据走纯决策方法 {@code shouldStartRx()}：测试模式下 {@code openPortNow} 本就不起读线程
 * （test.mode 豁免），守卫决策在测试里结构不可达，故决策单列成可断言方法（决策与副作用
 * 分离）。pause/resume 的无操作性以同步日志为据（调用返回即可断言）；生产开口分支的
 * [RX-SKIPPED] 由 PTY 真口用例覆盖。
 */
public class SerialSourcePortReadModeTest {

    private static final String PORT = "/dev/null";

    private SerialSourcePort newPort() {
        return new SerialSourcePort(new SerialInfo(PORT, 9600, 8, 1, 0, 0, 500), 1, null);
    }

    private SerialSourcePort newExclusiveDeclaredPort() {
        return new SerialSourcePort(new SerialInfo(PORT, 9600, 8, 1, 0, 0, 500)
                .readMode(ReadMode.STREAM_EXCLUSIVE), 1, null);
    }

    /**
     * 红（主判据）：直持流独占期间 reopen（现场 wedge recovery 形态）不得起读线程。
     * 修复前：无 shouldStartRx（编译红）；openPortNow 无条件 startReading。
     */
    @Test
    public void reopenWhileStreamExclusive_mustNotStartRxThread() {
        SerialSourcePort port = newPort();
        assertTrue("前置：推模式下 reopen 应起读线程", port.shouldStartRx());

        port.pauseEventAdapter();                         // Modbus 直持流：独占 + 停读线程
        port.closeFd("transaction-hard-timeout");         // ← SerialPortExecutor.performRecoveryNow

        assertFalse("独占模式下 reopen 不得起读线程（复活的读线程会吞掉 Modbus 应答）",
                port.shouldStartRx());
    }

    /** 行为锁 a（修复不得误伤）：推模式下 reopen 照常起读线程——serial 设备 DataListener 路径依赖它。 */
    @Test
    public void pushMode_startsRxThread() {
        SerialSourcePort port = newPort();

        port.closeFd("transaction-hard-timeout");

        assertTrue("推模式 reopen 必须起读线程（现场 serial 类设备能恢复的原因）", port.shouldStartRx());
    }

    /** 行为锁 b：resume 是逆操作——清独占，此后 reopen 恢复起读线程（可反复切换，非一次性粘滞）。 */
    @Test
    public void resumeAfterReopen_restoresPushMode() {
        SerialSourcePort port = newPort();
        port.pauseEventAdapter();
        port.closeFd("t1");
        assertFalse("前置：独占 reopen 不起读线程", port.shouldStartRx());

        port.resumeEventAdapter();                        // ← ModbusSerialPortWrapper.destroy()
        port.closeFd("t2");

        assertTrue("resume 后 reopen 必须恢复起读线程", port.shouldStartRx());
    }

    // ==================== 注册即独占（声明驱动形态） ====================

    /** 注册声明独占：openPortNow 守卫决策为不起读线程——读者 A 从头不存在（决策面）。 */
    @Test
    public void declaredExclusive_reopenMustNotStartRxThread() {
        SerialSourcePort port = newExclusiveDeclaredPort();

        port.closeFd("transaction-hard-timeout");

        assertFalse("注册声明独占：openPortNow 决策为不起读线程（现态：声明被忽略，恒 PUSH）",
                port.shouldStartRx());
    }

    /** 注册声明独占：pause 为无操作——无读线程可停，不置模式不打 [RX-PAUSED]。 */
    @Test
    public void declaredExclusive_pauseEventAdapterIsNoOp() {
        SerialSourcePort port = newExclusiveDeclaredPort();
        LogCapture logs = LogCapture.attachTo(SerialSourcePort.class);
        try {
            port.pauseEventAdapter();                     // 直持方 open 生命周期的既有调用（幂等保险路径）

            assertFalse("独占声明口 pause 不得改变读模式（口的模式由注册声明决定）", port.shouldStartRx());
            assertFalse("pause 对注册即独占口为无操作，不打 [RX-PAUSED]\n" + logs.timeline(),
                    logs.has("[RX-PAUSED]"));
        } finally {
            logs.close();
        }
    }

    /** 注册声明独占：resume 为无操作——不起读线程，不被直持方 destroy 生命周期改写成推模式。 */
    @Test
    public void declaredExclusive_resumeEventAdapterIsNoOp() {
        SerialSourcePort port = newExclusiveDeclaredPort();
        LogCapture logs = LogCapture.attachTo(SerialSourcePort.class);
        try {
            port.resumeEventAdapter();                    // 直持方 destroy 生命周期的既有调用（幂等保险路径）

            assertFalse("独占声明口 resume 不得拉起读线程（现态：无差别 respawn，读者 A 吞首个应答）",
                    port.shouldStartRx());
            assertFalse("resume 对注册即独占口为无操作，不打 [RX-RESUMED]\n" + logs.timeline(),
                    logs.has("[RX-RESUMED]"));
        } finally {
            logs.close();
        }
    }

    // ==================== 日志观测基建（ListAppender 惯用法，同 SerialSourcePortRetiredReopenGateTest） ====================

    /** 跨用例复用入口（同包真口用例挂 SerialSourcePort logger 断言生产开口分支日志）。 */
    static LogCapture attachCapture() {
        return LogCapture.attachTo(SerialSourcePort.class);
    }

    /**
     * 附加到目标类 logger 的 ListAppender 捕获器：断言日志事件（同步调用路径，调用返回即可断言）。
     * 附带摘下 logback 全局 TurboFilter（ErrorRateLimitFilter 对 WARN/ERROR 3s 窗口限频），
     * 用毕恢复。
     */
    static final class LogCapture implements AutoCloseable {
        private final ch.qos.logback.classic.Logger logger;
        private final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        private final ch.qos.logback.classic.Level originalLevel;
        private final List<ch.qos.logback.classic.turbo.TurboFilter> savedTurboFilters;

        private LogCapture(ch.qos.logback.classic.Logger logger) {
            this.logger = logger;
            this.originalLevel = logger.getLevel();
            logger.setLevel(ch.qos.logback.classic.Level.INFO);
            appender.start();
            logger.addAppender(appender);
            ch.qos.logback.classic.LoggerContext ctx =
                    (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
            this.savedTurboFilters = new ArrayList<>(ctx.getTurboFilterList());
            ctx.getTurboFilterList().clear();
        }

        static LogCapture attachTo(Class<?> clazz) {
            return new LogCapture((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(clazz));
        }

        private List<ch.qos.logback.classic.spi.ILoggingEvent> snapshot() {
            synchronized (appender) {
                return new ArrayList<>(appender.list);
            }
        }

        boolean has(String fragment) {
            return snapshot().stream().anyMatch(e -> e.getFormattedMessage().contains(fragment));
        }

        /** 断言失败时的诊断时间线（消息原样列出，一眼定位）。 */
        String timeline() {
            return snapshot().stream()
                    .map(e -> "  [" + e.getLevel() + "] " + e.getFormattedMessage())
                    .reduce("", (acc, line) -> acc + "\n" + line);
        }

        @Override
        public void close() {
            ch.qos.logback.classic.LoggerContext ctx =
                    (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
            ctx.getTurboFilterList().addAll(savedTurboFilters);
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }
    }
}
