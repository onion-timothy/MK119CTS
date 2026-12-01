package com.onionsoftware.mk119.commtestsuite.io.netty.packet;

import lombok.Getter;
import lombok.Setter;

import java.util.Arrays;
import java.util.List;

@Getter
@Setter
public class Modbus {
    protected byte uid;
    protected byte fc;
    protected int register;
    protected short requestSize;
    protected byte[] paramter;
    /**
     * 해석하면서 정해진 Modbus 예외 코드. 0 이면 없다. 01(지원하지 않는 FC), 03(FC16 의 개수·byte count) 을 여기 싣고,
     * 핸들러가 값 검사(03)·번지 검사(02)를 더 한 뒤 예외 응답을 낸다
     */
    protected int exception;

    public static final int EXCEPTION_ILLEGAL_FUNCTION = 0x01;
    public static final int EXCEPTION_ILLEGAL_DATA_ADDRESS = 0x02;
    public static final int EXCEPTION_ILLEGAL_DATA_VALUE = 0x03;

    public static final int FC_01 = 1;
    public static final int FC_02 = 2;
    public static final int FC_03 = 3;
    public static final int FC_04 = 4;
    public static final int FC_05 = 5;
    public static final int FC_06 = 6;
    public static final int FC_16 = 16;

    public static final List<Integer> SUPPORTED_FUNCTIONS;

    static {
        SUPPORTED_FUNCTIONS = Arrays.asList(FC_01, FC_02, FC_03, FC_04, FC_05, FC_06, FC_16);
    }

    public static final int MODBUS_RTU = 0;
    public static final int MODBUS_TCP = 1;
}
