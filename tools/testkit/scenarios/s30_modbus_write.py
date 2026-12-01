"""S30 — Modbus 쓰기 요청(FC6·FC16).

외부 마스터가 FC16(Write Multiple Registers)으로 레지스터 여럿을 쓰면 값이 ServerData 에 들어가고,
쓴 칸에 걸린 Simulation 의 stopOnControl 이 걸린다. 쓰기 하나이므로 덮는 칸 중 하나라도 더 높은 잠금(API)에
막히면 전부 쓰지 않는다. RTU 프레임은 CRC 를 데이터까지 포함한 프레임 전체에 건다.
FC5·FC6 의 TCP 응답은 요청을 그대로 돌려준다(예전에는 헤더 길이 칸이 값×2+3 으로 나갔다).
FC6 의 값 128(0x0080)도 다른 값처럼 쓰고 응답한다(예전에는 128개 읽기를 거르는 줄에 같이 걸렸다).
장비 레지스터 수를 넘는 번지(걸쳐 있기만 해도)는 읽기·쓰기 모두 예외 응답 02(Illegal Data Address)를 낸다.
예전에는 시작 번지가 범위 밖인 읽기는 응답이 없었고, 걸쳐 있는 읽기는 0 으로 채웠고, 쓰기는 값만 버리고 정상 응답했다.
"""
import socket
import struct
import time

import cts

NAME = 'Modbus 쓰기와 범위 밖 예외(02)'

TCP_PORT = cts.PORT_BASE + 300
RTU_PORT = cts.PORT_BASE + 301
SMALL_PORT = cts.PORT_BASE + 302


def exchange(port, frame, timeout=3):
    """요청 하나를 보내고 응답 bytes 를 받는다. 응답이 없으면 None"""
    s = socket.create_connection(('127.0.0.1', port), 5)
    try:
        s.sendall(frame)
        s.settimeout(timeout)
        try:
            data = s.recv(256)
            return data or None
        except socket.timeout:
            return None
    finally:
        s.close()


def tcp(pdu, tid=1):
    return struct.pack('>HHH', tid, 0, len(pdu)) + pdu


def fc16_pdu(addr, values, unit=1):
    return struct.pack('>BBHHB', unit, 16, addr, len(values), len(values) * 2) + struct.pack('>%dH' % len(values), *values)


def crc16(data):
    """Modbus RTU CRC. 낮은 바이트가 먼저 나간다"""
    crc = 0xFFFF
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return struct.pack('<H', crc)


def regs(did, start, n):
    return [cts.holding(did, start + i) for i in range(n)]


def run(ctx):
    dev = cts.add_device(cts.PREFIX + 's30_tcp', TCP_PORT, settings=cts.modbus_settings(unit_id=1))
    rtu_settings = dict(cts.modbus_settings(unit_id=1))
    rtu_settings['packetType'] = '0'
    rtu = cts.add_device(cts.PREFIX + 's30_rtu', RTU_PORT, settings=rtu_settings)
    small = cts.add_device(cts.PREFIX + 's30_small', SMALL_PORT, settings=cts.modbus_settings(unit_id=1, registers=100))
    did, rid, sid = dev['id'], rtu['id'], small['id']
    try:
        cts.add_simulation(did, 'flt', '3_100', [cts.policy(kind='STATIC', data_type='FP32AD', value=1)],
                           interval=1, stop_on_control=10)
        time.sleep(3)

        # 1. FC16 TCP
        ctx.given('MODBUS TCP 장비에 3_100 FP32AD(STATIC 1, stopOnControl 10초) Simulation 을 두고 '
                  'FC16 으로 100 부터 2개에 0x4148 0x0000(12.5) 를 쓴다')
        resp = exchange(TCP_PORT, tcp(fc16_pdu(100, [0x4148, 0x0000]), tid=0x1234))
        want = struct.pack('>HHHBBHH', 0x1234, 0, 6, 1, 16, 100, 2)
        ctx.check(resp == want, 'FC16 응답은 TID·길이 6·시작 주소·개수를 돌려준다',
                  '%s (기대 %s)' % (resp.hex() if resp else '(응답 없음)', want.hex()))
        time.sleep(1)
        got = regs(did, 100, 2)
        ctx.check(got == [0x4148, 0], '두 레지스터에 쓴 값이 들어간다', '%s (기대 [16712, 0])' % got)
        lk = cts.locks(did)
        ctx.check('3_100' in lk and '3_101' in lk, 'stopOnControl 10초가 그 Simulation 의 두 칸을 잠근다', lk)
        time.sleep(2)
        ctx.check(regs(did, 100, 2) == [0x4148, 0], '잠금 동안 Simulation(값 1)이 덮어쓰지 않는다', regs(did, 100, 2))

        # 2. API 잠금이 걸린 칸이 끼면 전부 쓰지 않는다
        ctx.given('3_201 에 API 로 7 을 쓰고 30초 잠근 뒤, FC16 으로 200 부터 3개에 11 22 33 을 쓴다')
        cts.write(did, '3_201', 7, lock_seconds=30)
        resp = exchange(TCP_PORT, tcp(fc16_pdu(200, [11, 22, 33])))
        ctx.check(resp is not None and len(resp) == 12, '응답은 평소대로 나간다', resp.hex() if resp else '(응답 없음)')
        time.sleep(1)
        got = regs(did, 200, 3)
        ctx.check(got == [0, 7, 0], '쓰기 하나가 덮는 칸 중 하나가 잠겨 있으면 아무 칸도 쓰지 않는다',
                  '%s (기대 [0, 7, 0])' % got)

        # 3. FC6 값 128
        ctx.given('FC6 으로 레지스터 300 에 128(0x0080) 을 쓴다')
        req = struct.pack('>BBHH', 1, 6, 300, 128)
        resp = exchange(TCP_PORT, tcp(req))
        ctx.check(resp == tcp(req), 'FC6 은 요청을 그대로 돌려준다(값 128 도)', resp.hex() if resp else '(응답 없음)')
        time.sleep(1)
        ctx.check(cts.holding(did, 300) == 128, '레지스터 300 이 128 이 된다', cts.holding(did, 300))

        ctx.given('FC5 로 코일 5 를 켠다(0xFF00)')
        req = struct.pack('>BBHH', 1, 5, 5, 0xFF00)
        resp = exchange(TCP_PORT, tcp(req))
        ctx.check(resp == tcp(req), 'FC5 도 요청을 그대로 돌려준다(헤더 길이 6)', resp.hex() if resp else '(응답 없음)')

        # 4. 잘못된 byte count
        ctx.given('FC16 의 byte count 를 개수×2 와 다르게(2개에 3바이트) 보낸다')
        bad = struct.pack('>BBHHB', 1, 16, 400, 2, 3) + b'\x00\x01\x02'
        resp = exchange(TCP_PORT, tcp(bad), timeout=2)
        ctx.check(resp is None, '해석하지 않고 응답도 하지 않는다', resp.hex() if resp else '(응답 없음)')
        ctx.check(cts.holding(did, 400) == 0, '레지스터 400 은 그대로 0', cts.holding(did, 400))

        # 5. RTU
        ctx.given('MODBUS RTU(packetType 0, TCP 위) 장비에 FC16 으로 50 부터 2개에 0x1234 0x5678 을 CRC 와 함께 보낸다')
        pdu = fc16_pdu(50, [0x1234, 0x5678])
        resp = exchange(RTU_PORT, pdu + crc16(pdu))
        head = struct.pack('>BBHH', 1, 16, 50, 2)
        ctx.check(resp == head + crc16(head), 'RTU 응답은 uid·FC·시작 주소·개수와 그 CRC 다',
                  '%s (기대 %s)' % (resp.hex() if resp else '(응답 없음)', (head + crc16(head)).hex()))
        time.sleep(1)
        got = regs(rid, 50, 2)
        ctx.check(got == [0x1234, 0x5678], '두 레지스터에 쓴 값이 들어간다', '%s (기대 [4660, 22136])' % got)

        ctx.given('같은 요청의 값 한 바이트를 바꿔 CRC 가 맞지 않게 보낸다')
        broken = bytearray(pdu + crc16(pdu))
        broken[8] ^= 0xFF
        resp = exchange(RTU_PORT, bytes(broken), timeout=2)
        ctx.check(resp is None, 'CRC 가 틀리면 응답하지 않는다', resp.hex() if resp else '(응답 없음)')

        # 6. 장비 레지스터 수(100)를 넘는 번지 → 예외 02
        def exc(fc):
            return tcp(struct.pack('>BBB', 1, fc | 0x80, 2))

        cases = [
            ('FC3 150 부터 2개', struct.pack('>BBHH', 1, 3, 150, 2), 3),
            ('FC4 98 부터 4개(걸침)', struct.pack('>BBHH', 1, 4, 98, 4), 4),
            ('FC1 96 부터 8개(걸침)', struct.pack('>BBHH', 1, 1, 96, 8), 1),
            ('FC5 코일 100', struct.pack('>BBHH', 1, 5, 100, 0xFF00), 5),
            ('FC6 150 에 5', struct.pack('>BBHH', 1, 6, 150, 5), 6),
            ('FC16 98 부터 4개(걸침)', fc16_pdu(98, [1, 2, 3, 4]), 16),
        ]
        ctx.given('레지스터 100개(0..99) 장비에 범위를 넘는 요청을 보낸다: ' + ', '.join(c[0] for c in cases))
        for label, pdu, fc in cases:
            resp = exchange(SMALL_PORT, tcp(pdu))
            ctx.check(resp == exc(fc), '%s → 예외 응답 %02X 02' % (label, fc | 0x80),
                      '%s (기대 %s)' % (resp.hex() if resp else '(응답 없음)', exc(fc).hex()))
        time.sleep(1)
        ctx.check(regs(sid, 98, 2) == [0, 0], '걸쳐 있는 FC16 은 범위 안 칸(98·99)도 쓰지 않는다', regs(sid, 98, 2))
        resp = exchange(SMALL_PORT, tcp(struct.pack('>BBHH', 1, 3, 98, 2)))
        ctx.check(resp is not None and resp[7:9] == b'\x03\x04', '범위 끝까지(98·99) 읽기는 정상 응답', resp.hex() if resp else '(응답 없음)')

        ctx.given('RTU 장비(레지스터 30000개)에 FC3 으로 40000 부터 2개를 읽는다')
        pdu = struct.pack('>BBHH', 1, 3, 40000, 2)
        resp = exchange(RTU_PORT, pdu + crc16(pdu))
        want = struct.pack('>BBB', 1, 0x83, 2)
        ctx.check(resp == want + crc16(want), 'RTU 예외 응답은 uid·83·02 와 그 CRC',
                  '%s (기대 %s)' % (resp.hex() if resp else '(응답 없음)', (want + crc16(want)).hex()))
    finally:
        cts.delete_device_tree(did)
        cts.delete_device_tree(rid)
        cts.delete_device_tree(sid)
