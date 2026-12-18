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
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import com.fazecast.jSerialComm.SerialPort;

/**
 * RTU 口注册即独占的真口契约（PTY 全链，零 mock）：以 {@link ReadMode#STREAM_EXCLUSIVE}
 * 声明注册真口，生产开口路径（SerialSource 构造内 registerSource → 执行者
 * sessionRegistered → openPortNow）从不拉起读线程（[RX-SKIPPED]），注册完成后到达的
 * 应答字节原样留给直持 {@code getSerialPort().getInputStream()}——读者 A 从头不存在，
 * 首个应答不再被读线程抢先吞掉（「先起后停」的旧形态：读线程被首批字节唤醒后丢弃
 * 本批再自退，每个会话首个事务白付一次超时重试）。
 *
 * <p>复现手段=现象本体：socat 真实 PTY 对 + 真 {@link JSerialCommTransport}；注册
 * 完成后主端立刻写 17 字节应答——修复前读者 A 抢先消费（推给 DataListener 路径），
 * 直持流读超时（红）。
 *
 * <p>测试环境豁免面：openPortNow 的 test.mode 分支会豁免 startReading（守卫结构不可达），
 * 本用例以系统属性临时离开测试模式走生产开口分支——surefire 串行单 JVM + finally 恢复，
 * 环境判定读取点只在端口构造（测试线程），无并发读。socat 不可用的环境 Assume 跳过。
 *
 * @author coffee
 */
public class SerialSourcePortExclusivePtyTest {

    /** 17 字节应答（Modbus RTU 形态首应答，对应现场「本批 17 B 未投递」）。 */
    private static final byte[] RESPONSE = {
            0x01, 0x03, 0x0C, 0x00, 0x25, 0x00, 0x26, 0x00, 0x27, 0x00,
            0x28, 0x00, 0x29, 0x00, 0x2A, (byte) 0xD4, 0x3A};

    private SerialSourcePort port;
    private JSerialCommTransport transport;
    private Process socat;
    private File ptyA;
    private File ptyB;

    @Test(timeout = 30_000)
    public void declaredExclusive_productionOpen_neverStartsReader_directStreamReceivesBytes() throws Exception {
        openRealPtyPair();
        String savedTestMode = System.getProperty("test.mode");
        String savedJunit = System.getProperty("junit");
        try {
            // 离开测试模式：走生产开口分支（test.mode 分支豁免 startReading，守卫决策结构不可达）
            System.setProperty("test.mode", "false");
            System.clearProperty("junit");

            port = new SerialSourcePort(new SerialInfo(ptyA.getAbsolutePath(), 9600, 8, 1, 0, 0, 500)
                    .readMode(ReadMode.STREAM_EXCLUSIVE), 3, null);
            transport = (JSerialCommTransport) port.transport();

            SerialSourcePortReadModeTest.LogCapture logs = SerialSourcePortReadModeTest.attachCapture();
            try {
                // 注册=生产开口路径：SerialSource 构造内 registerSource → openPortNow（有界等待回执）
                new SerialSource(port, "exclusive-pty-view");
                assertFalse("注册即独占：读者 A 从头不存在（现态：openPortNow 无条件起读线程）",
                        rxThreadAlive());
                assertTrue("生产开口分支应打 [RX-SKIPPED]（不起读线程）\n" + logs.timeline(),
                        logs.has("[RX-SKIPPED]"));
            } finally {
                logs.close();
            }

            // 注册完成（fd 已开）后立刻写 17 字节：直持流必须原样收到（修复前被读者 A 吞进推路径）
            try (FileOutputStream master = new FileOutputStream(ptyB)) {
                master.write(RESPONSE);
                master.flush();
            }
            byte[] received = readExactly(port.getSerialPort(), RESPONSE.length, 3000);
            assertArrayEquals("直持 InputStream 必须原样收到 17 字节（应答不被读线程抢先吞掉）",
                    RESPONSE, received);
        } finally {
            restoreProperty("test.mode", savedTestMode);
            restoreProperty("junit", savedJunit);
        }
    }

    // ==================== PTY 布线与工具 ====================

    /** 起真实 PTY 对（socat，零 mock 全链）。 */
    private void openRealPtyPair() throws IOException {
        File dir = Files.createTempDirectory("exclusive-pty").toFile();
        dir.deleteOnExit();
        ptyA = new File(dir, "ptyA");
        ptyB = new File(dir, "ptyB");
        try {
            socat = new ProcessBuilder("socat", "-d", "-d",
                    "pty,raw,echo=0,link=" + ptyA.getAbsolutePath(),
                    "pty,raw,echo=0,link=" + ptyB.getAbsolutePath())
                    .redirectErrorStream(true).start();
        } catch (IOException socatUnavailable) {
            Assume.assumeNoException("socat 不可用，注册即独占真口用例跳过", socatUnavailable);
        }
        awaitTrue("PTY link 就绪", () -> ptyA.exists() && ptyB.exists(), 5000);
    }

    /** 读线程名（NamedThreadFactory 加 -0 序号）：存在=推模型读者在跑。 */
    private boolean rxThreadAlive() {
        String expected = "serial-rx-" + ptyA.getAbsolutePath() + "-0";
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals(expected)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 直持流定长读（有界期限，逐段累积）：修前读者 A 吞字节 → 读恒超时 0 字节（红）；
     * 修后应答留在内核缓冲 → 直持读原样收齐。
     */
    private static byte[] readExactly(SerialPort serialPort, int expected, long deadlineMs) throws IOException {
        byte[] buffer = new byte[expected];
        int total = 0;
        long deadline = System.currentTimeMillis() + deadlineMs;
        try (InputStream in = serialPort.getInputStream()) {
            while (total < expected && System.currentTimeMillis() < deadline) {
                int n = in.read(buffer, total, expected - total);
                if (n > 0) {
                    total += n;
                } else if (n < 0) {
                    break;   // -1=口已关：如实失败（红）
                }
            }
        }
        if (total != expected) {
            return new byte[0];   // 不以半截内容伪装成功：不足额即红
        }
        return buffer;
    }

    private static void restoreProperty(String key, String savedValue) {
        if (savedValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, savedValue);
        }
    }

    @After
    public void tearDown() {
        if (transport != null) {
            transport.stopReading();
        }
        if (port != null) {
            port.executor().retire();   // 终态 CLOSED：关 fd + 撤读线程（有界等待回执）
        }
        if (socat != null) {
            socat.destroy();
            socat = null;
        }
    }
}
