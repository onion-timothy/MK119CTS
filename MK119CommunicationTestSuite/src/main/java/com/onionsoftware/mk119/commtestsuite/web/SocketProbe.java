package com.onionsoftware.mk119.commtestsuite.web;

import java.io.IOException;
import java.net.BindException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolFamily;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;

/**
 * Settings 의 Socket Test. 그 주소·포트가 지금 열려 있는지 운영체제와 무관하게 판정한다.
 * <p>
 * 예전에는 netstat 출력을 정규식으로 읽어 macOS·Windows 만 판정했고 Linux 는 늘 false 였다
 * (요즘 Linux 에는 netstat 이 기본으로 없기도 하다).
 * <ul>
 *   <li>TCP: 접속해 본다. host 가 와일드카드(0.0.0.0·::·*)면 127.0.0.1 로 접속한다. 접속되면 열려 있다.</li>
 *   <li>UDP: 같은 주소에 바인딩해 본다(SO_REUSEADDR 끔, IPv4·IPv6 따로). 바인딩이 거절되면 누가 쓰고 있으므로 열려 있다.
 *       CTS 의 UDP 채널은 SO_REUSEADDR 을 켜지만 이 소켓이 끄므로 바인딩이 실패한다.</li>
 * </ul>
 */
public final class SocketProbe {
    static final int CONNECT_TIMEOUT_MS = 500;

    private SocketProbe() {
    }

    public static boolean isListening(String host, String transport, int port) {
        if ("UDP".equalsIgnoreCase(transport)) return udpInUse(host, port);
        return tcpAccepts(host, port);
    }

    static boolean isWildcard(String host) {
        String h = host == null ? "" : host.trim();
        return h.isEmpty() || h.equals("0.0.0.0") || h.equals("::") || h.equals("[::]") || h.equals("*");
    }

    private static boolean tcpAccepts(String host, int port) {
        String target = isWildcard(host) ? "127.0.0.1" : host.trim();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(target, port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 주소 가족마다 따로 바인딩해 본다. 자바는 기본으로 IPv6 듀얼스택 소켓을 쓰는데, macOS 에서는 이 소켓이
     * IPv4 로만 열린 포트(다른 프로그램)와 충돌하지 않는다. 그래서 IPv4 전용·IPv6 전용 채널로 각각 시도해
     * 하나라도 거절되면 쓰이고 있다고 본다(CTS 자신의 채널은 듀얼스택이라 IPv6 쪽에서 걸린다).
     */
    private static boolean udpInUse(String host, int port) {
        if (isWildcard(host)) {
            return bindRefused(StandardProtocolFamily.INET, new InetSocketAddress("0.0.0.0", port))
                    || bindRefused(StandardProtocolFamily.INET6, new InetSocketAddress("::", port));
        }
        try {
            InetAddress addr = InetAddress.getByName(host.trim());
            ProtocolFamily family = addr instanceof Inet6Address ? StandardProtocolFamily.INET6 : StandardProtocolFamily.INET;
            return bindRefused(family, new InetSocketAddress(addr, port));
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean bindRefused(ProtocolFamily family, InetSocketAddress at) {
        try (DatagramChannel ch = DatagramChannel.open(family)) {
            ch.setOption(StandardSocketOptions.SO_REUSEADDR, false);
            ch.bind(at);
            return false;
        } catch (BindException e) {
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            // 이 머신에 없는 주소이거나 그 주소 가족을 쓸 수 없다 — 여기서 열려 있다고 볼 수 없다
            return false;
        }
    }
}
