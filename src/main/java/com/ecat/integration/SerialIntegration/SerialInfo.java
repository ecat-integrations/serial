package com.ecat.integration.SerialIntegration;

import com.ecat.integration.TcpIntegration.config.TcpConfig;

import java.util.Objects;

/**
 * SerialInfo is a class that holds the configuration details
 * for a serial port connection, including port name, baud rate,
 * data bits, stop bits, and parity.
 * 
 * @author coffee
 */
public class SerialInfo {
    // 串口号
    String portName;
    // 波特率
    Integer baudrate;
    // 数据位
    Integer dataBits;
    // 停止位
    Integer stopBits;
    // 奇偶校验位
    Integer parity;
    // 流控 (0 = disabled, 使用 SerialPort.FLOW_CONTROL_* 常量 OR 组合)
    int flowControl;
    // 超时时间（毫秒），默认 500
    int timeout = 500;
    // 传输通道（默认 SERIAL——存量构造路径零迁移）
    SerialTransport transport = SerialTransport.SERIAL;
    // 串口服务器地址（TCP 档；portName 即 host:port 派生串，注册表键复用）
    String tcpHost;
    // 串口服务器端口（TCP 档）
    Integer tcpPort;
    // TCP 档连接参数整块（TcpCommSettings.parse 产出：重连 maxReconnectAttempts/reconnectTimeout
    // 与 connectionTimeout 等）——TcpTransport 构造连接的唯一参数源（tcp 层自愈重连的参数
    // 面，§3.4 重连分工：连接重连归 tcp 层）。TCP 档唯一产出口=SerialCommSettings.parse，
    // 恒非 null；settingsMatch 不比较本块（TCP 档物理身份只由 host/port 构成，重连参数
    // 变更经 reconfigure 不触发端口重建——与 timeout-only 既有口径一致）
    TcpConfig tcpConfig;
    /** 注册时声明的读模式。声明在注册信息里而非事后叫停——开口即独占，读线程从头不存在。 */
    ReadMode readMode = ReadMode.PUSH;

    public SerialInfo(String portName, Integer baudrate, Integer dataBits, Integer stopBits, Integer parity) {
        this(portName, baudrate, dataBits, stopBits, parity, 0);
    }

    public SerialInfo(String portName, Integer baudrate, Integer dataBits, Integer stopBits, Integer parity, int flowControl) {
        this(portName, baudrate, dataBits, stopBits, parity, flowControl, 500);
    }

    public SerialInfo(String portName, Integer baudrate, Integer dataBits, Integer stopBits, Integer parity, int flowControl, int timeout) {
        this.portName = portName;
        this.baudrate = baudrate;
        this.dataBits = dataBits;
        this.stopBits = stopBits;
        this.parity = parity;
        this.flowControl = flowControl;
        this.timeout = timeout;
    }

    /**
     * 链式设置读模式声明，紧跟构造函数使用；配置在构造期定型，不提供运行期改模式的方法。
     */
    public SerialInfo readMode(ReadMode mode) {
        this.readMode = Objects.requireNonNull(mode, "readMode");
        return this;
    }

    /**
     * 比较端口通信设置是否一致（不包含 timeout）。
     * 跨传输通道必不匹配；TCP 档物理身份只由 host/port 构成（UART 参数在串口服务器硬件侧，
     * 本机不持有）；SERIAL 档比既有五参数 + 流控，语义不变。
     */
    public boolean settingsMatch(SerialInfo other) {
        if (other == null) return false;
        if (transport != other.transport) return false;
        if (transport == SerialTransport.TCP) {
            return Objects.equals(this.tcpHost, other.tcpHost)
                    && Objects.equals(this.tcpPort, other.tcpPort);
        }
        return Objects.equals(this.portName, other.portName)
                && Objects.equals(this.baudrate, other.baudrate)
                && Objects.equals(this.dataBits, other.dataBits)
                && Objects.equals(this.stopBits, other.stopBits)
                && Objects.equals(this.parity, other.parity)
                && this.flowControl == other.flowControl;
    }

    /**
     * 返回通信设置的描述字符串，用于日志输出
     */
    public String settingsDescription() {
        if (transport == SerialTransport.TCP) {
            return "transport=tcp, port=" + portName
                    + ", tcpHost=" + tcpHost
                    + ", tcpPort=" + tcpPort;
        }
        return "port=" + portName
                + ", baudrate=" + baudrate
                + ", dataBits=" + dataBits
                + ", stopBits=" + stopBits
                + ", parity=" + parity
                + ", flowControl=" + flowControl;
    }

    @Override
    public String toString() {
        return "SerialInfo{" +
                "portName='" + portName + '\'' +
                ", baudrate=" + baudrate +
                ", dataBits=" + dataBits +
                ", stopBits=" + stopBits +
                ", parity=" + parity +
                ", flowControl=" + flowControl +
                ", timeout=" + timeout +
                ", transport=" + transport +
                ", tcpHost=" + tcpHost +
                ", tcpPort=" + tcpPort +
                '}';
    }
}
