/*
 * Copyright (c) 2026 ECAT Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ecat.integration.SerialIntegration;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ecat.core.CommTrace.CommTraceBuffer;
import com.ecat.core.CommTrace.CommTraceDirection;
import com.ecat.core.CommTrace.CommTraceEvent;
import com.ecat.core.CommTrace.CommTraceFilter;
import com.ecat.core.CommTrace.CommTraceTransport;
import com.ecat.integration.SerialIntegration.Listener.SerialDataListener;
import com.fazecast.jSerialComm.SerialPort;

/**
 * RX 迹聚合的四种冲出触发与数据面零延迟契约（RX 迹按帧记一条的触发面补测）：
 * <ul>
 *   <li>TX 边界冲出——写前把未冲出 RX 迹收口成一条（请求/应答分界，应答前的请求侧
 *       留痕不被静默窗拖延）；</li>
 *   <li>退休冲出——口退役（终态 CLOSED 后无人再冲）前把未冲出 RX 迹落地成一条；</li>
 *   <li>尺寸上限冲出——攒到 {@link CommTraceEvent#MAX_PAYLOAD_BYTES} 即冲出（单帧迹
 *       上限=迹事件载荷截断常量，不另立魔数）；</li>
 *   <li>消费者投递不被聚合延迟——字节到达即 notifySources（数据面零变化），先于任何
 *       冲出触发。</li>
 * </ul>
 *
 * <p>确定性手段：静默冲出定时器经 {@link FakeSerialTimers} 缝捕获且测试永不点火——
 * 静默触发在本类结构不可达，冲出归因（tx-boundary/retire/size-cap）无歧义；事件面用
 * 执行者屏障 {@code awaitEventLoopForTest} 确认已发生；「冲出前迹为零」的中间态断言
 * 同时是聚合不逐块记迹的行为锁（逐块记迹的旧形态在此直接红）。
 *
 * @author coffee
 */
public class SerialPortExecutorRxTraceFlushTriggersTest {

    /** 五字节应答帧（Modbus 形态）。 */
    private static final byte[] FRAME = {0x01, 0x03, 0x02, 0x12, 0x34};

    private FakeSerialTimers timers;

    @Before
    public void setUp() {
        timers = new FakeSerialTimers();
    }

    @After
    public void tearDown() {
        timers.close();
    }

    // ==================== TX 边界冲出 ====================

    /**
     * 未冲出 RX 迹在写前收口成一条：写 ack 返回时（happens-before），RX 迹已冲出——
     * 归因恰为 tx-boundary，写后不残留未冲出字节。
     */
    @Test
    public void pendingRxTraceFlushedAtTxBoundaryBeforeWrite() throws Exception {
        SerialSourcePort port = newPort("FLUSH-TX-PORT");
        LogCapture logs = LogCapture.attachTo(SerialPortExecutor.class);
        long since = CommTraceBuffer.instance().latestSeq();

        port.handleIncomingData(FRAME, FRAME.length);
        port.executor().awaitEventLoopForTest();
        assertEquals("聚合中不得逐块记迹（静默/TX 边界才冲出）", 0, rxCount(portNameOf(port), since));

        Boolean ok = port.asyncSendData(new byte[]{0x01}).get(10, TimeUnit.SECONDS);
        assertTrue("写成功", ok);

        List<CommTraceEvent> rx = queryRx(portNameOf(port), since);
        assertEquals("TX 边界冲出：RX 迹恰 1 条整帧", 1, rx.size());
        assertEquals(FRAME.length, rx.get(0).getOriginalLength());
        assertTrue("冲出归因=tx-boundary（写前收口）\n" + logs.timeline(), logs.has("tx-boundary"));
    }

    // ==================== 退休冲出 ====================

    /**
     * 口退役（最后一份注销 → 终态 CLOSED）前未冲出 RX 迹落地成一条：终态后无人再冲，
     * 不落地即丢帧迹。retire 事件有界等待 ack，返回即退役已处理（同步断言点）。
     */
    @Test
    public void pendingRxTraceFlushedOnRetire() throws Exception {
        SerialSourcePort port = newPort("FLUSH-RETIRE-PORT");
        LogCapture logs = LogCapture.attachTo(SerialPortExecutor.class);
        long since = CommTraceBuffer.instance().latestSeq();

        port.handleIncomingData(FRAME, FRAME.length);
        port.executor().awaitEventLoopForTest();
        assertEquals("聚合中不得逐块记迹", 0, rxCount(portNameOf(port), since));

        port.executor().retire();

        List<CommTraceEvent> rx = queryRx(portNameOf(port), since);
        assertEquals("退休冲出：RX 迹恰 1 条整帧", 1, rx.size());
        assertEquals(FRAME.length, rx.get(0).getOriginalLength());
        assertTrue("冲出归因=retire\n" + logs.timeline(), logs.has("retire"));
    }

    // ==================== 尺寸上限冲出 ====================

    /**
     * 攒到载荷上限立即冲出（不等静默）：两块连续到达（300+200=500B）在口执行线程相邻
     * 处理，第二块入缓冲即达上限同步冲出恰 1 条整帧——上限语义是对「帧长超过迹载荷
     * 截断常量」的流式长帧兜底。
     */
    @Test
    public void pendingRxTraceFlushedAtPayloadCap() throws Exception {
        SerialSourcePort port = newPort("FLUSH-CAP-PORT");
        LogCapture logs = LogCapture.attachTo(SerialPortExecutor.class);
        long since = CommTraceBuffer.instance().latestSeq();

        byte[] part1 = new byte[300];
        byte[] part2 = new byte[200];
        port.handleIncomingData(part1, part1.length);
        port.handleIncomingData(part2, part2.length);
        port.executor().awaitEventLoopForTest();

        List<CommTraceEvent> rx = queryRx(portNameOf(port), since);
        assertEquals("尺寸上限冲出：恰 1 条整帧（不逐块记迹）", 1, rx.size());
        assertEquals(CommTraceEvent.MAX_PAYLOAD_BYTES, rx.get(0).getOriginalLength());
        assertTrue("冲出归因=size-cap\n" + logs.timeline(), logs.has("size-cap"));
    }

    // ==================== 数据面零延迟 ====================

    /**
     * 字节到达即投递监听器（数据面零变化），先于任何冲出触发：屏障确认字节事件已处理
     * 时监听器已收到完整帧，而迹面仍在聚合中（RX 迹为零）——聚合只影响记迹，不影响
     * 数据通道时序。
     */
    @Test
    public void listenerNotifiedImmediately_beforeTraceFlush() throws Exception {
        SerialSourcePort port = newPort("FLUSH-IMMEDIATE-PORT");
        SerialSource source = new SerialSource(port, "immediate-delivery-view");
        List<byte[]> received = new CopyOnWriteArrayList<>();
        CountDownLatch delivered = new CountDownLatch(1);
        source.addDataListener(new SerialDataListener() {
            @Override
            public void onDataReceived(byte[] data, int length) {
                byte[] copy = new byte[length];
                System.arraycopy(data, 0, copy, 0, length);
                received.add(copy);
                delivered.countDown();
            }

            @Override
            public void onError(Exception ex) {
                // 测试监听器无错误路径
            }
        });
        long since = CommTraceBuffer.instance().latestSeq();

        port.handleIncomingData(FRAME, FRAME.length);
        port.executor().awaitEventLoopForTest();

        assertEquals("监听器在字节事件处理点已收到完整帧（数据面零延迟）", 1, received.size());
        assertArrayEquals(FRAME, received.get(0));
        // notifyListeners 在口执行线程 handleBytes 内同步回调：屏障返回即已投递，latch 恒已开
        assertTrue("投递经执行者事件点完成（屏障一致性）", delivered.await(2, TimeUnit.SECONDS));
        assertEquals("迹面仍在聚合中（未冲出前不记迹）", 0, rxCount(portNameOf(port), since));
    }

    // ==================== helpers ====================

    /** 建测试口：mock 串口（写走真实 performWrite 方法体；注册后 openPortNow 见 mock 已开即短路）。 */
    private SerialSourcePort newPort(String portName) {
        SerialSourcePort port = new SerialSourcePort(
                new SerialInfo("/dev/tty" + portName, 9600, 8, 1, 0, 0, 500), 3, null);
        SerialPort serialPort = mockSerialPort();
        port.serialPort = serialPort;
        return port;
    }

    private static SerialPort mockSerialPort() {
        SerialPort serialPort = mock(SerialPort.class);
        when(serialPort.isOpen()).thenReturn(true);
        when(serialPort.bytesAvailable()).thenReturn(0);
        when(serialPort.writeBytes(any(byte[].class), anyLong()))
                .thenAnswer(inv -> inv.<byte[]>getArgument(0).length);
        return serialPort;
    }

    private String portNameOf(SerialSourcePort port) {
        return port.getPortName();
    }

    private CommTraceFilter rxFilter(String portName) {
        return new CommTraceFilter(CommTraceTransport.SERIAL, portName, null,
                CommTraceDirection.RX, null);
    }

    private List<CommTraceEvent> queryRx(String portName, long since) {
        return CommTraceBuffer.instance().query(rxFilter(portName), 100, since);
    }

    private int rxCount(String portName, long since) {
        return queryRx(portName, since).size();
    }

    // ==================== 日志观测基建（ListAppender 惯用法，同 SerialSourcePortRetiredReopenGateTest） ====================

    /**
     * 附加到目标类 logger 的 ListAppender 捕获器（DEBUG 档以捕获 [TRACE] 迹冲出行）：
     * 同步调用路径，调用返回即可断言。附带摘下 logback 全局 TurboFilter（ErrorRateLimitFilter
     * 对 WARN/ERROR 限频），用毕恢复。
     */
    private static final class LogCapture implements AutoCloseable {
        private final ch.qos.logback.classic.Logger logger;
        private final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        private final ch.qos.logback.classic.Level originalLevel;
        private final List<ch.qos.logback.classic.turbo.TurboFilter> savedTurboFilters;

        private LogCapture(ch.qos.logback.classic.Logger logger) {
            this.logger = logger;
            this.originalLevel = logger.getLevel();
            logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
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
