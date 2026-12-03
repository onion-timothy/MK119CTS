"""S28 — OPC UA 장비와 게이트웨이.

OPC UA 장비 하나가 Milo 서버 하나다. Simulation target 하나가 Variable 노드 하나이고, 값은 ServerData 에서 꺼내 간다.
게이트웨이는 하위 장비(Modbus 등)의 target 을 노드로 내고, 같은 값을 장비 프로토콜과 OPC UA 두 길로 읽을 수 있다.
클라이언트는 표준 라이브러리로 짠 최소 구현(opcua_min.py)이다. 설계: docs/OPC_UA_SIMULATION_DESIGN.md §12.3
"""
import base64
import socket
import struct
import time
import urllib.request

import cts
from opcua_min import UaClient, UaError, status_name

NAME = 'OPC UA 노드와 게이트웨이'

UA_PORT = cts.PORT_BASE + 280
MB_PORT = cts.PORT_BASE + 281
GW_PORT = cts.PORT_BASE + 282
SEC_PORT = cts.PORT_BASE + 283
USR_PORT = cts.PORT_BASE + 284


def fc3(port, addr, count, unit=1):
    """Modbus TCP holding register 읽기. 레지스터 값 목록"""
    s = socket.create_connection(('127.0.0.1', port), 5)
    try:
        s.sendall(struct.pack('>HHHB', 1, 0, 6, unit) + struct.pack('>BHH', 3, addr, count))
        s.settimeout(5)
        data = s.recv(256)
        n = data[8]
        return list(struct.unpack('>%dH' % (n // 2), data[9:9 + n]))
    finally:
        s.close()


def connect(port, path='/', tries=30):
    """서버가 막 떴을 수 있으니 붙을 때까지 기다린다"""
    last = None
    for _ in range(tries):
        try:
            return UaClient('opc.tcp://127.0.0.1:%d%s' % (port, path))
        except Exception as e:
            last = e
            time.sleep(0.3)
    raise last


def port_open(port):
    try:
        socket.create_connection(('127.0.0.1', port), 1).close()
        return True
    except OSError:
        return False


def wait(cond, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.2)
    return cond()


def run(ctx):
    ua = mb = gw = sec = usr = None
    try:
        # ── 자기 노드 ───────────────────────────────────────────────
        ctx.given('OPC UA 장비(path /cts)에 SEQUENCE Double, STATIC Int32(stopOnControl 10), Read only UInt16 노드를 둔다')
        ua = cts.add_device(cts.PREFIX + 's28ua', UA_PORT, protocol='OPC_UA', settings={'endpointPath': '/cts'})['id']
        cts.ok('/simulation/addSimulation', 'PUT', {
            'device': {'id': ua}, 'name': 'temp', 'target': 's=Line1.Temperature', 'interval': 1, 'enabled': 1,
            'stopOnControl': 0, 'policies': [cts.policy(kind='SEQUENCE', data_type='FP64HA', value=[1.5, 2.5, 3.5])]})
        cts.ok('/simulation/addSimulation', 'PUT', {
            'device': {'id': ua}, 'name': 'cmd', 'target': 'ns=2;s=Line1.Cmd', 'interval': 1, 'enabled': 1,
            'stopOnControl': 10, 'policies': [cts.policy(kind='STATIC', data_type='SI32DA', value=0)]})
        cts.ok('/simulation/addSimulation', 'PUT', {
            'device': {'id': ua}, 'name': 'fixed', 'target': 'ns=2;i=7', 'interval': 1, 'enabled': 1, 'readOnly': 1,
            'stopOnControl': 0, 'policies': [cts.policy(kind='STATIC', data_type='UI16BA', value=42)]})
        sims = cts.ok('/simulation/simulations/%d' % ua)
        ctx.check(sorted(s['target'] for s in sims) == ['ns=2;i=7', 'ns=2;s=Line1.Cmd', 'ns=2;s=Line1.Temperature']
                  and [s['readOnly'] for s in sims if s['name'] == 'fixed'] == [1],
                  'target 은 ns=2; 를 붙여 저장하고 Read only 가 남는다', sims)

        status, body = cts.api('/simulation/addSimulation', 'PUT', {
            'device': {'id': ua}, 'name': 'dup', 'target': 'ns=2;s=Line1.Temperature', 'interval': 1, 'enabled': 1,
            'policies': [cts.policy(kind='STATIC', data_type='FP64HA', value=1)]})
        ctx.check(status == 400 and 'already used by simulation "temp"' in str(body),
                  '같은 노드는 한 번만 등록한다(노드 하나 = 타입 하나)', '%s %s' % (status, body))

        c = connect(UA_PORT, '/cts')
        try:
            ctx.given('클라이언트로 Browse·Read·Subscribe 한다')
            objects = c.browse('i=85')
            root = [n for n in objects if n[0] == cts.PREFIX + 's28ua']
            folder = c.browse(root[0][1]) if root else []
            ctx.check([n[0] for n in folder] == ['Line1', '7'],
                      'Objects/<장비 이름> 아래 Line1 폴더와 숫자 노드 7', folder)
            # 시뮬레이션 첫 실행은 0~2초 지터 뒤다. 첫 값(SourceTimestamp)이 생길 때까지 기다린다
            wait(lambda: c.read('ns=2;s=Line1.Temperature').source_ts, 4)
            dv = c.read('ns=2;s=Line1.Temperature')
            ctx.check(dv.vtype == 'Double' and dv.status == 0 and dv.value in (1.5, 2.5, 3.5),
                      'SEQUENCE 노드는 Double·Good 이고 시퀀스 값 중 하나', dv)
            c.subscribe(['ns=2;s=Line1.Temperature'])
            seen = set()
            end = time.time() + 6
            while time.time() < end and len(seen) < 2:
                for _, v in c.publish():
                    seen.add(v.value)
            ctx.check(len(seen) >= 2, '구독으로 바뀌는 값이 온다', sorted(seen))

            ctx.given('Int32 노드에 쓰고, 타입이 다르거나 Read only 인 노드에 쓴다')
            st = c.write('ns=2;s=Line1.Cmd', 5, 'Int32')
            snap = cts.snapshot(ua)
            ctx.check(st == 0 and snap['payload']['nodes'].get('ns=2;s=Line1.Cmd') == 5
                      and 'ns=2;s=Line1.Cmd' in snap['locks'],
                      '쓴 값이 ServerData 에 들어가고 stopOnControl 이 그 노드를 잠근다',
                      '%s %s %s' % (status_name(st), snap['payload']['nodes'], snap['locks']))
            st = c.write('ns=2;s=Line1.Cmd', 5.0, 'Double')
            ctx.check(st == 0x80740000, 'Int32 노드에 Double 은 Bad_TypeMismatch', status_name(st))
            st = c.write('ns=2;i=7', 9, 'UInt16')
            ctx.check(st == 0x803B0000 and c.read('ns=2;i=7').value == 42,
                      'Read only 노드는 Bad_NotWritable 이고 값은 그대로', status_name(st))
            status, body = cts.write(ua, 'ns=2;i=7', 9, 'UI16BA', lock_seconds=5)
            ctx.check(status == 200 and c.read('ns=2;i=7').value == 9,
                      'Read only 는 클라이언트 쓰기에만 걸린다 — REST 쓰기는 된다', '%s %s' % (status, body))

            ctx.given('REST 로 Temperature 를 잠근 뒤 클라이언트가 쓴다')
            cts.write(ua, 'ns=2;s=Line1.Temperature', 77, 'FP64HA', lock_seconds=5)
            st = c.write('ns=2;s=Line1.Temperature', 99.0, 'Double')
            ctx.check(st == 0 and c.read('ns=2;s=Line1.Temperature').value == 77,
                      '잠금에 막힌 쓰기는 Good 이고 값은 그대로(읽기 전용과 구분된다)', status_name(st))
        finally:
            c.close()

        ctx.given('STATUS 에러(Bad_SensorFailure, 값 비움, hold 3초)를 Temperature 에 건다')
        temp_id = [x['id'] for x in cts.ok('/simulation/simulations/%d' % ua) if x['name'] == 'temp'][0]
        # 앞 단계의 API 잠금(5초)이 풀린 뒤에 건다. 더 높은 잠금에 막히면 STATUS 는 품질도 걸지 않는다(§7.4)
        wait(lambda: 'ns=2;s=Line1.Temperature' not in cts.locks(ua), 8)
        status_err = cts.add_error(ua, 'STATUS', frequency=100, interval=1, simulation_id=temp_id, hold=3,
                                   status_code='Bad_SensorFailure')
        c = connect(UA_PORT, '/cts')
        try:
            hit = wait(lambda: c.read('ns=2;s=Line1.Temperature').status == 0x808C0000, 5)
            snap = cts.snapshot(ua)
            ctx.check(hit and snap['payload'].get('quality', {}).get('ns=2;s=Line1.Temperature') == 'Bad_SensorFailure',
                      '클라이언트가 노드 품질 Bad_SensorFailure 를 받고 Server Data 에도 실린다',
                      '%s %s' % (status_name(c.read('ns=2;s=Line1.Temperature').status), snap['payload'].get('quality')))
            cts.delete_error(status_err)
            back = wait(lambda: c.read('ns=2;s=Line1.Temperature').status == 0, 6)
            ctx.check(back, '에러를 지우면 hold 가 끝난 뒤 Good 으로 돌아온다', status_name(c.read('ns=2;s=Line1.Temperature').status))
        finally:
            c.close()

        ctx.given('DISCONNECT 에러(4초)를 건다')
        eid = cts.add_error(ua, 'DISCONNECT', frequency=100, interval=1, duration=4)
        closed = wait(lambda: not port_open(UA_PORT), 6)
        cts.delete_error(eid)
        reopened = wait(lambda: port_open(UA_PORT), 8)
        ctx.check(closed and reopened, '포트가 닫혔다가 에러가 풀리면 다시 열린다', 'closed=%s reopened=%s' % (closed, reopened))

        # ── 보안(3단계) ────────────────────────────────────────────
        # 이 클라이언트는 암호화를 못 한다. 보안이 걸린 길이 보안 없는 접속을 막는지만 본다(암호화 접속은 OpcUaSecurityTest)
        ctx.given('보안 장비(Basic256Sha256 Sign & Encrypt, 사용자 cts)와 None·사용자 인증 장비를 만들고 보안·인증 없이 붙어 본다')
        sec = cts.add_device(cts.PREFIX + 's28sec', SEC_PORT, protocol='OPC_UA', settings={
            'securityPolicy': 'Basic256Sha256_SignAndEncrypt', 'userName': 'cts', 'userPassword': 'secret'})['id']
        usr = cts.add_device(cts.PREFIX + 's28usr', USR_PORT, protocol='OPC_UA', settings={
            'userName': 'cts', 'userPassword': 'secret'})['id']
        wait(lambda: port_open(SEC_PORT) and port_open(USR_PORT), 10)
        try:
            connect(SEC_PORT, tries=1).close()
            got = 'connected'
        except UaError as e:
            got = status_name(e.status)
        except Exception as e:
            got = type(e).__name__
        ctx.check(got != 'connected', '보안 엔드포인트만 있는 장비에는 None 세션을 열 수 없다', got)
        try:
            connect(USR_PORT, tries=1).close()
            got = 'connected'
        except UaError as e:
            got = status_name(e.status)
        ctx.check(got != 'connected', '사용자 인증 장비는 Anonymous 를 거절한다', got)

        ctx.given('보안 장비의 인증서를 내려받는다: GET /api/devices/{id}/opcua/certificate?format=der|pem, …/info')
        with urllib.request.urlopen(cts.API + '/devices/%d/opcua/certificate?format=der' % sec, timeout=10) as f:
            der, disposition = f.read(), f.headers.get('Content-Disposition', '')
        status, pem = cts.api('/devices/%d/opcua/certificate?format=pem' % sec, raw=True)
        info = cts.ok('/devices/%d/opcua/certificate/info' % sec)
        b64 = ''.join(l for l in pem.splitlines() if not l.startswith('-----'))
        ctx.check(der[:1] == b'\x30' and 'cts-%ss28sec.der' % cts.PREFIX in disposition
                  and pem.startswith('-----BEGIN CERTIFICATE-----') and base64.b64decode(b64) == der,
                  'DER 파일과 같은 내용의 PEM 을 준다(공개 인증서만)', '%d bytes, %s' % (len(der), disposition))
        ctx.check(info.get('applicationUri') == 'urn:onionsoftware:cts:server:%ss28sec' % cts.PREFIX
                  and len(info.get('thumbprint', '')) == 40 and 'localhost' in info.get('dnsNames', []),
                  '정보에 applicationUri·SHA-1 thumbprint·SAN(localhost 포함)이 있다', info)
        status, body = cts.api('/devices/%d/opcua/certificate' % ua)
        ctx.check(status == 404 and 'Security or User name' in str(body),
                  '보안·사용자 인증이 없는 장비는 인증서가 없다(404)', '%s %s' % (status, body))

        # ── 게이트웨이 ──────────────────────────────────────────────
        ctx.given('Modbus 장비(3_10 UI32CB stopOnControl 30, 4_20 SI16AB)와 그것을 하위 장비로 품은 OPC UA 게이트웨이를 만든다')
        mb = cts.add_device(cts.PREFIX + 's28mb', MB_PORT, settings=cts.modbus_settings())['id']
        cts.add_simulation(mb, 'u32', '3_10', [cts.policy(kind='STATIC', data_type='UI32CB', value=70000)],
                           interval=1, stop_on_control=30)
        cts.add_simulation(mb, 'ir', '4_20', [cts.policy(kind='STATIC', data_type='SI16AB', value=-5)], interval=1)
        body = cts.device_body(cts.PREFIX + 's28gw', GW_PORT, protocol='OPC_UA', settings={})
        body['memberIds'] = [mb]
        gw = cts.ok('/device/addDevice', 'PUT', body)['id']
        members = cts.ok('/devices/%d/members' % gw)
        ctx.check([m['id'] for m in members] == [mb], '하위 장비 목록이 저장된다', members)

        body['id'] = gw
        body['memberIds'] = [gw]
        status, text = cts.api('/device/updateDevice', 'POST', body)
        ctx.check(status == 400 and text == 'A device cannot be a member of itself.',
                  '자기 자신은 하위 장비가 될 수 없다', '%s %s' % (status, text))

        time.sleep(2.5)
        g = connect(GW_PORT)
        try:
            node = 'ns=2;s=%ss28mb.3_10' % cts.PREFIX
            dv = g.read(node)
            regs = fc3(MB_PORT, 10, 2)
            as_modbus = (regs[1] << 16) | regs[0]          # UI32CB: C D A B
            ctx.check(dv.vtype == 'UInt32' and dv.value == 70000 and as_modbus == 70000,
                      '같은 값을 Modbus(FC3)와 OPC UA 로 읽어 같다', 'ua=%s %s, modbus=%s %s' % (dv.vtype, dv.value, regs, as_modbus))

            st = g.write(node, 123456, 'UInt32')
            regs = fc3(MB_PORT, 10, 2)
            ctx.check(st == 0 and ((regs[1] << 16) | regs[0]) == 123456,
                      'OPC UA 로 쓴 값을 Modbus 로 읽는다', '%s %s' % (status_name(st), regs))
            st = g.write('ns=2;s=%ss28mb.4_20' % cts.PREFIX, 1, 'Int16')
            ctx.check(st == 0x803B0000, 'Input Register(4_) 노드는 Modbus 처럼 쓸 수 없다 — Bad_NotWritable', status_name(st))

            snap = cts.snapshot(gw)
            ctx.check([(m['name'], m['status']) for m in snap['payload'].get('members', [])] == [(cts.PREFIX + 's28mb', 'Running')],
                      'Server Data 화면에 하위 장비 목록이 실린다', snap['payload'].get('members'))

            ctx.given('하위 장비를 장비 목록에서 지운다(게이트웨이는 그대로 떠 있다)')
            # 화면의 장비 삭제와 같은 길. 시뮬레이션을 먼저 하나씩 지우면 노드를 만들 근거가 없어져 노드가 사라진다
            cts.ok('/device/deleteDevice/%d' % mb, 'DELETE')
            mb = None
            dv = g.read(node)
            ctx.check(dv.status == 0x80890000, '지워진 하위 장비의 노드는 Bad_ConfigurationError', status_name(dv.status))
            rows = cts.ok('/devices/%d/members' % gw)
            ctx.check(len(rows) == 1 and rows[0]['exists'] is False,
                      '게이트웨이의 하위 장비 행은 남는다(외래키 없음)', rows)
        finally:
            g.close()
    finally:
        for d in (gw, mb, ua, sec, usr):
            if d:
                cts.delete_device_tree(d)
    check_stop_during_startup(ctx)


def _listening(port):
    """이 머신에서 그 TCP 포트를 누가 잡고 있는가(바인딩해 보아 판정한다)"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        s.bind(('0.0.0.0', port))
        return False
    except OSError:
        return True
    finally:
        s.close()


def check_stop_during_startup(ctx):
    """
    시동 중에 멈춰도 포트·인증서 폴더가 남지 않는다. 시동과 정지는 요청과 동기다.
    예전에는 만들자마자 지우거나 켜자마자 끄면 리스닝 소켓이 앱을 다시 띄울 때까지 남았고(다시 켜면 Address already in use),
    보안 장비는 인증서를 만드는 중에 폴더가 지워져 NoSuchFileException ERROR 가 났다.
    """
    import os
    pki = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', '..', 'MK119CommunicationTestSuite', 'pki', 'opcua')
    port = cts.PORT_BASE + 19
    base = {'endpointPath': '/cts', 'maxSessions': '10', 'historySize': '10'}
    for label, settings in (('보안 없음', dict(base)), ('Basic256Sha256 Sign', dict(base, securityPolicy='Basic256Sha256_Sign'))):
        ctx.given('OPC UA 장비(%s)를 만들자마자 지운다' % label)
        d = cts.ok('/device/addDevice', 'PUT', cts.device_body(cts.PREFIX + 's28race', port, protocol='OPC_UA', settings=settings))
        st, _ = cts.api('/device/deleteDevice/%d' % d['id'], 'DELETE')
        left = os.path.isdir(os.path.join(pki, str(d['id'])))
        ctx.check(st == 200 and not _listening(port) and not left,
                  '삭제가 돌아오면 포트가 비어 있고 인증서 폴더도 없다', (st, _listening(port), left))

    ctx.given('꺼진 OPC UA 장비를 켜자마자 끄고, 다시 켠다')
    d = cts.ok('/device/addDevice', 'PUT', cts.device_body(cts.PREFIX + 's28toggle', port, protocol='OPC_UA',
                                                           settings=dict(base), enabled=0))
    try:
        cts.ok('/device/setEnabled/%d/1' % d['id'], 'POST')
        cts.ok('/device/setEnabled/%d/0' % d['id'], 'POST')
        off = _listening(port)
        cts.ok('/device/setEnabled/%d/1' % d['id'], 'POST')
        on = port_open(port)
        ctx.check(not off and on, '끈 직후 포트가 비고, 다시 켜면 요청이 돌아올 때 이미 열려 있다', (off, on))
    finally:
        cts.delete_device_tree(d['id'])
    ctx.check(not _listening(port), '지우면 포트가 빈다', port)
