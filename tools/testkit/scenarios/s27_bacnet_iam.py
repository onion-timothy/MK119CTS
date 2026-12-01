"""S27 — BACnet 주기 I-Am (docs/BACNET_PERIODIC_IAM_DESIGN.md §7.1).

BACNET 장비의 broadcast 를 127.0.0.1 로 두면 I-Am 이 127.0.0.1:47808 유니캐스트로 온다.
시험 쪽 소켓을 127.0.0.1:47808 에 묶어 받는다. 같은 망의 다른 장비에는 나가지 않는다.

  - iAmInterval 비움 = 끔, 2초 = 2초 간격, 저장해서 4초로 바꾸면 4초 간격
  - 주기 I-Am 은 BVLC 0x0b, NPDU·APDU 는 Who-Is 응답(0x0a)과 같다
  - NPDU 는 로컬 장비 모양(control 0x00, SNET·SADR 없음)이다 (docs/BACNET_DEVICE_ENDPOINT_DESIGN.md §4)
  - 장비 포트로 보낸 ReadProperty 는 같은 포트에서 로컬 NPDU 로 응답한다
  - System Error(DISCARD) 동안 보내지 않고, 풀리면 다시 보낸다
  - 받은 I-Am 은 수신(Last RX)으로 치지 않는다
  - Who-Is 범위는 양 끝을 포함하고, 3바이트 상한(4194303)도 읽는다
"""
import socket
import threading
import time
import cts

NAME = 'BACnet 주기 I-Am'

INSTANCE = 65000      # 기존 장비(1–10)와 겹치지 않는 인스턴스
BACNET_PORT = 47808


class Listener:
    """127.0.0.1:47808 로 오는 패킷을 (받은 시각, 바이트)로 모은다."""

    def __init__(self):
        self.s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, 'SO_REUSEPORT'):
            self.s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        self.s.bind(('127.0.0.1', BACNET_PORT))
        self.s.settimeout(0.2)
        self.got = []
        self.lock = threading.Lock()
        self.alive = True
        self.t = threading.Thread(target=self._loop, daemon=True)
        self.t.start()

    def _loop(self):
        while self.alive:
            try:
                b, _ = self.s.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            with self.lock:
                self.got.append((time.time(), b))

    def since(self, t0, function=None):
        """t0 이후 받은 우리 장비의 I-Am. function 이 있으면 BVLC 함수로 거른다."""
        with self.lock:
            rows = list(self.got)
        return [(t, b) for t, b in rows
                if t >= t0 and is_iam_of(b, INSTANCE) and (function is None or b[1] == function)]

    def close(self):
        self.alive = False
        self.s.close()


def is_iam_of(b, instance):
    """우리 인코더 모양(NPDU control 0x00)의 I-Am 이고 Device Identifier 가 instance 인지."""
    if len(b) < 13 or b[0] != 0x81 or b[4] != 0x01 or b[5] != 0x00:
        return False
    apdu = 6
    if b[apdu] != 0x10 or b[apdu + 1] != 0x00 or b[apdu + 2] != 0xC4:
        return False
    oid = int.from_bytes(b[apdu + 3:apdu + 7], 'big')
    return (oid >> 22) == 8 and (oid & 0x3FFFFF) == instance


def gaps(rows):
    ts = [t for t, _ in rows]
    return [round(b - a, 2) for a, b in zip(ts, ts[1:])]


def show(b):
    return ' '.join('%02X' % x for x in b) if b else '(없음)'


def bip(apdu, function=0x0B, control=0x00):
    rest = bytes([1, control]) + apdu
    return bytes([0x81, function]) + (4 + len(rest)).to_bytes(2, 'big') + rest


def ctx_tag(tag, n):
    data = n.to_bytes(1 if n < 0x100 else 2 if n < 0x10000 else 3, 'big')
    return bytes([(tag << 4) | 0x08 | len(data)]) + data


def who_is(low=None, high=None):
    apdu = b'\x10\x08'
    if low is not None:
        apdu += ctx_tag(0, low) + ctx_tag(1, high)
    return bip(apdu)


def send(port, b):
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        u.sendto(b, ('127.0.0.1', port))
    finally:
        u.close()


def ask(port, b, wait=2.0):
    """보내고 응답 하나를 받는다. (바이트, 보낸 쪽 주소). 응답이 없으면 (b'', None)."""
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.settimeout(wait)
    try:
        u.sendto(b, ('127.0.0.1', port))
        return u.recvfrom(4096)
    except socket.timeout:
        return b'', None
    finally:
        u.close()


def device(name):
    return [d for d in cts.ok('/device/devices') if d['name'] == name][0]


def set_interval(name, value):
    d = device(name)
    cs = dict(d['communicationSettings'])
    cs['iAmInterval'] = value
    d['communicationSettings'] = cs
    cts.ok('/device/updateDevice', 'POST', d)


def dash_row(did):
    return [r for r in cts.ok('/dashboard')['devices'] if r['id'] == did][0]


def run(ctx):
    port = cts.PORT_BASE + 270
    name = cts.PREFIX + 'BACNET_IAM'
    lis = Listener()
    try:
        _run(ctx, lis, name, port)
    finally:
        lis.close()
        cts.sweep()


def _run(ctx, lis, name, port):
    cts.add_device(name, port, protocol='BACNET', transport='UDP',
                   settings={'deviceInstanceId': str(INSTANCE), 'broadcast': '127.0.0.1', 'iAmInterval': ''})
    did = device(name)['id']

    # ── 꺼짐 ──
    ctx.given('BACNET 장비(인스턴스 %d, broadcast 127.0.0.1, iAmInterval 비움)를 만들고 5초 동안 127.0.0.1:47808 을 듣는다' % INSTANCE)
    t0 = time.time()
    time.sleep(5)
    got = lis.since(t0)
    ctx.check(len(got) == 0, 'I-Am 없음', '%d개' % len(got))

    # ── 수신 무시 ──
    ctx.given('시험 쪽에서 장비 포트로 I-Am(NPDU control 0x00) 하나와 예전 CTS 모양(SNET 2·SADR) I-Am 하나를 보낸다')
    before = dash_row(did).get('lastRxAgoMs')
    send(port, bytes.fromhex('810b0015' '0100' '1000' 'c4020003e8' '2205c4' '9103' '220278'))
    send(port, bytes.fromhex('810b001e' '0108000206000000000063' '1000' 'c402000063' '2205c4' '9100' '220278'))
    time.sleep(0.5)
    after = dash_row(did).get('lastRxAgoMs')
    ctx.check(before is None and after is None, '대시보드 Last RX 가 생기지 않는다(I-Am 은 수신으로 치지 않음)',
              'before=%s after=%s' % (before, after))

    # ── Who-Is 응답 ──
    ctx.given('Who-Is(범위 없음)를 장비 포트로 보낸다')
    t0 = time.time()
    send(port, who_is())
    time.sleep(1.0)
    got = lis.since(t0)
    row = dash_row(did)
    ctx.check(len(got) == 1 and got[0][1][1] == 0x0A, 'I-Am 하나, BVLC 0x0a(지금처럼)',
              '%d개 %s' % (len(got), show(got[0][1]) if got else ''))
    ctx.check(row.get('lastRxAgoMs') is not None, 'Who-Is 는 수신으로 친다(Last RX 가 생김)', 'lastRxAgoMs=%s' % row.get('lastRxAgoMs'))
    unicast = got[0][1] if got else b''

    # ── ReadProperty: 받은 포트에서 로컬 NPDU 로 응답 ──
    ctx.given('ReadProperty(device,%d, object-name) 를 DADR 없이 장비 포트로 보낸다' % INSTANCE)
    req = bip(bytes([0x00, 0x05, 0x21, 0x0C]) + bytes([0x0C]) + ((8 << 22) | INSTANCE).to_bytes(4, 'big')
              + bytes([0x19, 77]), function=0x0A, control=0x04)
    r, src = ask(port, req)
    ctx.check(src is not None and src[1] == port, '응답이 요청을 받은 장비 포트(%d)에서 나온다' % port, str(src))
    ctx.check(r[:2] == b'\x81\x0a' and r[4:6] == b'\x01\x00' and r[6:9] == b'\x30\x21\x0c' and name.encode() in r,
              'BVLC 81 0a, NPDU 01 00(로컬 장비), ComplexACK invoke 0x21, object-name = 장비 이름', show(r))

    ctx.given('Who-Is 범위 [%d, %d], [0, 4194303](상한 3바이트), [1, 10] 을 차례로 보낸다' % (INSTANCE, INSTANCE))
    res = []
    for low, high in ((INSTANCE, INSTANCE), (0, 4194303), (1, 10)):
        t0 = time.time()
        send(port, who_is(low, high))
        time.sleep(0.8)
        res.append(len(lis.since(t0, 0x0A)))
    ctx.check(res == [1, 1, 0], '응답 1·1·0 (양 끝 포함, 3바이트 상한, 범위 밖 무응답)', str(res))

    # ── 켜짐 ──
    ctx.given('iAmInterval 을 2 로 저장하고 7초 동안 듣는다')
    t0 = time.time()
    set_interval(name, '2')
    time.sleep(7)
    got = lis.since(t0, 0x0B)
    g = gaps(got)
    ctx.check(len(got) >= 3, '7초 안에 3개 이상', '%d개' % len(got))
    ctx.check(g and all(1.5 <= x <= 2.5 for x in g), '간격 2초 ± 0.5초', str(g))
    ctx.check(got and got[0][0] - t0 <= 3.0, '첫 전송은 저장 직후 0–2초 지터 안(재기동 시간 포함 3초 안)',
              '%.2f초' % (got[0][0] - t0) if got else '')

    # ── 패킷 ──
    b = got[0][1] if got else b''
    ctx.check(b[:2] == b'\x81\x0b' and b[4:6] == b'\x01\x00' and is_iam_of(b, INSTANCE),
              'BVLC 81 0b, NPDU 01 00(SNET·SADR 없음), Device Identifier = device,%d' % INSTANCE, show(b))
    ctx.check(unicast and b[2:] == unicast[2:], 'BVLC 함수 말고는 Who-Is 응답과 바이트가 같다',
              '%s / %s' % (show(b), show(unicast)))

    # ── 주기 변경 ──
    ctx.given('iAmInterval 을 4 로 저장하고 11초 동안 듣는다')
    set_interval(name, '4')
    t0 = time.time()
    time.sleep(11)
    got = lis.since(t0, 0x0B)
    g = gaps(got)
    ctx.check(len(got) >= 2 and all(3.5 <= x <= 4.5 for x in g), '간격 4초 ± 0.5초', '%d개 %s' % (len(got), g))
    lr = dash_row(did).get('lastRxAgoMs')
    # 저장하면 장비가 다시 떠서 Last RX 가 비워진다(None). 그 뒤 수신이 있었다면 11초 안쪽 값이 된다.
    ctx.check(lr is None or lr > 10000, '주기 I-Am 을 보내는 동안 Last RX 가 새로 찍히지 않는다 (저장 뒤 수신 없음)',
              'lastRxAgoMs=%s' % lr)

    # ── System Error ──
    ctx.given('DISCARD 에러(빈도 100%, 주기 60초, 유지 10초)를 건다')
    eid = cts.add_error(did, 'DISCARD', frequency=100, interval=60, duration=10)
    start = None
    deadline = time.time() + 8
    while time.time() < deadline:
        if dash_row(did).get('error'):
            start = time.time()
            break
        time.sleep(0.2)
    if start is None:
        ctx.check(False, 'DISCARD 에러가 활성화된다', '8초 안에 활성화되지 않음')
        return
    end = None
    while time.time() < start + 15:
        if not dash_row(did).get('error'):
            end = time.time()
            break
        time.sleep(0.2)
    if end is None:
        ctx.check(False, 'DISCARD 에러가 풀린다', '15초 안에 풀리지 않음')
        return
    during = [t for t, _ in lis.since(start, 0x0B) if t < end - 0.3]
    ctx.check(len(during) == 0, '에러 동안 I-Am 없음 (%.1f초 관찰)' % (end - start), '%d개' % len(during))
    cts.delete_error(eid)
    time.sleep(5)
    after = lis.since(end, 0x0B)
    ctx.check(len(after) >= 1, '풀린 뒤 5초 안에 다시 온다', '%d개' % len(after))
