package com.ecat.integration.SerialIntegration;

/**
 * 串口读模式：PUSH=推模式（口起读线程，到达字节推给设备）；STREAM_EXCLUSIVE=直持独占
 * （不开读线程，消费方直接持 InputStream/OutputStream 读写，如 Modbus RTU）。
 *
 * @author coffee
 */
public enum ReadMode { PUSH, STREAM_EXCLUSIVE }
