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

import static com.ecat.integration.SerialIntegration.Await.awaitTrue;
import static com.ecat.integration.SerialIntegration.Await.realTimeWindow;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ecat.core.CommTrace.CommTraceBuffer;
import com.ecat.core.CommTrace.CommTraceDirection;
import com.ecat.core.CommTrace.CommTraceEvent;
import com.ecat.core.CommTrace.CommTraceFilter;
import com.ecat.core.CommTrace.CommTraceTransport;

/**
 * RX 追踪粒度契约（未来修复形态的真子）：sweeper 在真机低波特率（如 9600）下每次 read
 * 通常只拿到 1 字节（1 字节约 1.04ms 到达），执行者逐读块调 {@code traceRx}，于是
 * CommTrace 把一帧 9 字节记成 9 条 1 字节 RX——一字符一行既不可读，又把环形缓冲逐出，
 * 排障现场恰好丢最需要的前文。修复后的形态应是按帧记录：整帧（滴灌完毕后线路静默）
 * 在 CommTrace 中恰 1 条 RX 且 payload 长度等于帧长。
 *
 * <p>复现手段=现象本体：对端 PTY 主端以 1 字节/ms 固定周期滴灌一帧（低波特率逐字节
 * 到达的节拍是墙钟量，ScheduledExecutorService 固定周期，非同步手段）；断言侧全部走
 * 「事件已发生」判据（Await 条件轮询 + 执行者事件屏障），静默窗以 Await.realTimeWindow
 * 声明（帧边界墙钟语义）。链路零 mock：socat 真实 PTY 对 + 真 JSerialCommTransport
 * sweeper（生产 respawn 接线 resumeEventAdapter）→ handleIncomingData → 执行者事件
 * → handleBytes → traceRx → CommTraceBuffer。socat 不可用的环境 Assume 跳过。
 *
 * <p>断言按帧而非按字节条数：本测试钉的是「修复后 CommTrace 中该帧的呈现形态」，
 * 中间态（几条、每条多长）正是失败诊断要暴露的复现证据（长度表 + 相邻事件时间差）。
 *
 * @author coffee
 */
public class SerialPortExecutorRxTraceGranularityTest {

    /** 滴灌帧（Modbus 形态的 9 字节应答：01 03 04 00 25 00 00 D4 3A）。 */
    private static final byte[] FRAME = {
            0x01, 0x03, 0x04, 0x00, 0x25, 0x00, 0x00, (byte) 0xD4, 0x3A};

    /** 滴灌节拍：9600 波特率字节约 1.04ms 一个，1 字节/ms 同形。 */
    private static final long DRIP_PERIOD_MS = 1;

    /** 滴灌完毕后的线路静默窗（ms）：帧边界判定的墙钟语义。 */
    private static final long SILENCE_WINDOW_MS = 60;

    private SerialSourcePort port;
    private JSerialCommTransport transport;
    private ScheduledExecutorService dripper;
    private Process socat;
    private File ptyA;
    private File ptyB;

    @Before
    public void setUp() {
        port = new SerialSourcePort(new SerialInfo("/dev/ttyRX-GRANULARITY", 9600, 8, 1, 0, 0, 500), 3, null);
        transport = (JSerialCommTransport) port.transport();
        dripper = Executors.newSingleThreadScheduledExecutor();
    }

    @After
    public void tearDown() {
        transport.stopReading();
        if (dripper != null) {
            dripper.shutdownNow();
        }
        if (socat != null) {
            socat.destroy();
            socat = null;
        }
    }

    /**
     * 9600 波特率逐字节滴灌一帧 → CommTrace RX 必须按帧恰 1 条（payload 9 字节）。
     * 现状（逐读块 traceRx）为逐字节多条，本断言即修复契约，修复落地前红。
     */
    @Test(timeout = 15_000)
    public void byteByByteArrival_frameTracedAsExactlyOneRxOfFullLength() throws Exception {
        openRealPtyWithHotSweeper();

        // 探针字节证明 sweeper 已热（读线程在消费且全链已落 CommTrace），since 探针后取，
        // 滴灌字节流与探针在 CommTrace 账面上彻底隔离
        long probeSince = CommTraceBuffer.instance().latestSeq();
        try (FileOutputStream peer = new FileOutputStream(ptyB)) {
            peer.write(new byte[]{0x55});
            peer.flush();
            awaitTrue("探针字节经全链落 CommTrace（sweeper 已热）",
                    () -> rxCountSince(probeSince) >= 1, 5000);
            sinceAnchor = CommTraceBuffer.instance().latestSeq();

            // 1 字节/ms 固定周期滴灌整帧（现象本体节拍）；完成以 latch 显现，不猜时刻
            AtomicInteger sent = new AtomicInteger();
            CountDownLatch dripDone = new CountDownLatch(1);
            AtomicReference<IOException> dripFailure = new AtomicReference<>();
            ScheduledFuture<?> beat = dripper.scheduleAtFixedRate(() -> {
                int i = sent.get();
                if (i >= FRAME.length || dripFailure.get() != null) {
                    return;
                }
                try {
                    peer.write(FRAME[i]);
                    peer.flush();
                } catch (IOException e) {
                    dripFailure.set(e);
                    dripDone.countDown();
                    return;
                }
                if (sent.incrementAndGet() >= FRAME.length) {
                    dripDone.countDown();
                }
            }, 0, DRIP_PERIOD_MS, TimeUnit.MILLISECONDS);
            try {
                assertTrue("滴灌须在 5s 内完成（1 字节/ms × 9 + 调度余量）",
                        dripDone.await(5, TimeUnit.SECONDS));
            } finally {
                beat.cancel(false);
            }
            if (dripFailure.get() != null) {
                throw new UncheckedIOException("对端写入失败", dripFailure.get());
            }
            assertEquals("滴灌必须恰好发出整帧", FRAME.length, sent.get());

            // 事件已发生判据：RX 总字节数 ≥ 帧长（修复前后两形态都满足，与断言解耦）
            awaitTrue("整帧字节全部经全链落 CommTrace", () -> rxBytesSince(sinceAnchor) >= FRAME.length, 5000);
            port.executor().awaitEventLoopForTest();

            // 静默窗：滴灌完毕线路静默，窗长覆盖修复后合帧所需的到达间隔（帧边界墙钟语义）
            realTimeWindow("滴灌后线路静默窗（帧边界判定的墙钟语义，非同步猜测）", SILENCE_WINDOW_MS);
        }

        List<CommTraceEvent> rx = CommTraceBuffer.instance().query(rxFilter(), 100, sinceAnchor);
        String dump = renderDiagnostic(rx);
        System.out.println(dump);

        if (rx.size() != 1 || rx.get(0).getOriginalLength() != FRAME.length) {
            fail(
                    "RX 追踪粒度契约未满足：一帧 " + FRAME.length + " 字节在低波特率逐字节到达时"
                            + "必须按帧记录为恰 1 条 RX（payload " + FRAME.length + " 字节），"
                            + "实际 " + rx.size() + " 条——逐读块 traceRx 把帧拆成了逐字节记录，"
                            + "CommTrace 一字符一行且环形缓冲被逐出。\n" + dump);
        }
        assertEquals(CommTraceDirection.RX, rx.get(0).getDirection());
    }

    // ==================== PTY + 真 sweeper 布线 ====================

    /** 起真实 PTY 对（socat）、口开 A 端、按生产 respawn 接线拉起真 sweeper 读线程。 */
    private void openRealPtyWithHotSweeper() throws IOException {
        File dir = Files.createTempDirectory("rx-granularity-pty").toFile();
        dir.deleteOnExit();
        ptyA = new File(dir, "ptyA");
        ptyB = new File(dir, "ptyB");
        try {
            socat = new ProcessBuilder("socat", "-d", "-d",
                    "pty,raw,echo=0,link=" + ptyA.getAbsolutePath(),
                    "pty,raw,echo=0,link=" + ptyB.getAbsolutePath())
                    .redirectErrorStream(true).start();
        } catch (IOException socatUnavailable) {
            Assume.assumeNoException("socat 不可用，RX 粒度契约用例跳过", socatUnavailable);
        }
        awaitTrue("PTY link 就绪", () -> ptyA.exists() && ptyB.exists(), 5000);
        port.serialInfo = new SerialInfo(ptyA.getAbsolutePath(), 9600, 8, 1, 0, 0, 500);
        org.junit.Assert.assertTrue("真实 PTY 打开必须成功", transport.open());
        port.resumeEventAdapter(); // 生产 respawn 接线：readSink → handleIncomingData → 执行者事件
        awaitTrue("sweeper 读线程在跑", () -> rxThreadAlive(ptyA.getAbsolutePath()), 5000);
    }

    private static boolean rxThreadAlive(String portName) {
        String expected = "serial-rx-" + portName + "-0";
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals(expected)) {
                return true;
            }
        }
        return false;
    }

    private CommTraceFilter rxFilter() {
        return new CommTraceFilter(CommTraceTransport.SERIAL, ptyA.getAbsolutePath(), null,
                CommTraceDirection.RX, null);
    }

    private int rxCountSince(long since) {
        return CommTraceBuffer.instance().query(rxFilter(), 100, since).size();
    }

    private int rxBytesSince(long since) {
        return CommTraceBuffer.instance().query(rxFilter(), 100, since).stream()
                .mapToInt(CommTraceEvent::getOriginalLength).sum();
    }

    /** since 锚（探针消费完后取，滴灌字节与探针在 CommTrace 账面上隔离）。 */
    private long sinceAnchor;

    // ==================== 失败诊断转储 ====================

    /**
     * 复现证据：实际 RX 条数、每条 payload 长度、相邻事件 tsMicros 差（逐字节到达的
     * 时间形貌）。断言失败信息与 System.out 同文，便于从 surefire 报告直接引用。
     */
    private static String renderDiagnostic(List<CommTraceEvent> rx) {
        String lengths = rx.stream()
                .map(e -> String.valueOf(e.getOriginalLength()))
                .collect(Collectors.joining(", "));
        StringBuilder gaps = new StringBuilder();
        for (int i = 1; i < rx.size(); i++) {
            if (gaps.length() > 0) {
                gaps.append(", ");
            }
            gaps.append(rx.get(i).getTsMicros() - rx.get(i - 1).getTsMicros()).append("us");
        }
        return "RX-GRANULARITY|events=" + rx.size()
                + "|lengths=[" + lengths + "]"
                + "|gapsMicros=[" + gaps + "]"
                + "|expected=1 event of " + FRAME.length + "B";
    }
}
