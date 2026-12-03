package com.onionsoftware.mk119.commtestsuite.web;

import org.junit.jupiter.api.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Socket Test 판정. 실제 소켓을 열고 닫아 본다(운영체제 명령을 쓰지 않으므로 어디서나 같다) */
class SocketProbeTest {

    @Test
    void tcpListeningOnWildcardIsSeenThroughLoopback() throws Exception {
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress(0));
            int port = server.getLocalPort();
            assertTrue(SocketProbe.isListening("0.0.0.0", "TCP", port));
            assertTrue(SocketProbe.isListening("127.0.0.1", "TCP", port));
        }
    }

    @Test
    void tcpClosedPortIsNotListening() throws Exception {
        int port;
        try (ServerSocket server = new ServerSocket(0)) {
            port = server.getLocalPort();
        }
        assertFalse(SocketProbe.isListening("0.0.0.0", "TCP", port));
    }

    @Test
    void udpPortInUseIsListening() throws Exception {
        // CTS 의 UDP 채널처럼 SO_REUSEADDR 을 켜고 묶는다
        try (DatagramSocket used = new DatagramSocket(null)) {
            used.setReuseAddress(true);
            used.bind(new InetSocketAddress(0));
            int port = used.getLocalPort();
            assertTrue(SocketProbe.isListening("0.0.0.0", "UDP", port));
        }
    }

    @Test
    void udpPortHeldByIpv4OnlySocketIsListening() throws Exception {
        // 다른 프로그램이 IPv4 전용으로 연 포트. 자바 기본(IPv6 듀얼스택) 소켓은 macOS 에서 이와 충돌하지 않는다
        try (java.nio.channels.DatagramChannel v4 = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET)) {
            v4.bind(new InetSocketAddress("0.0.0.0", 0));
            int port = ((InetSocketAddress) v4.getLocalAddress()).getPort();
            assertTrue(SocketProbe.isListening("0.0.0.0", "UDP", port));
            assertTrue(SocketProbe.isListening("127.0.0.1", "UDP", port));
        }
    }

    @Test
    void udpFreePortIsNotListening() throws Exception {
        int port;
        try (DatagramSocket probe = new DatagramSocket(0)) {
            port = probe.getLocalPort();
        }
        assertFalse(SocketProbe.isListening("0.0.0.0", "UDP", port));
        assertFalse(SocketProbe.isListening(InetAddress.getLoopbackAddress().getHostAddress(), "UDP", port));
    }
}
