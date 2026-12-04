package com.ecat.integration.SerialIntegration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 【RED】口级读取模式契约（bugs/bug-record-20261204-142156，Windows 现场：对端断线恢复后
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
 * <p>判据走纯决策方法 {@code shouldStartRx()}：测试模式下 {@code openPortNow} 本就不起读线程
 * （test.mode 豁免），守卫决策在测试里结构不可达，故决策单列成可断言方法（决策与副作用
 * 分离）。reopen 路径的 [RX-SKIPPED] 日志属生产取证面，由 e2e/现场覆盖。
 */
public class SerialSourcePortReadModeTest {

    private static final String PORT = "/dev/null";

    private SerialSourcePort newPort() {
        return new SerialSourcePort(new SerialInfo(PORT, 9600, 8, 1, 0, 0, 500), 1, null);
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
}
