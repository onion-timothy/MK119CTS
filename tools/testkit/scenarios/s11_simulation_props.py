"""S11 — Value Simulation 의 나머지 프로퍼티와 즉시 편집 API.

s01 이 STATIC / RANDOM / ACCUMULATE 를 봤다. 여기서는 설명서가 약속한 나머지를 본다.

  SEQUENCE            숫자 목록을 차례로 돌려 쓴다
  stopOnControl < 0   제어를 받으면 영구 정지 (DB 에 enabled=0 기록)
  즉시 편집 API       편집기에 들어가지 않고 값/범위/목록만 고친다
  누적 초기화         ACCUMULATE 를 초기값부터 다시 시작한다
"""
import socket
import struct
import time
import cts

NAME = 'Simulation 프로퍼티와 즉시 편집'

UNIT = 1


def run(ctx):
    # ── SEQUENCE ───────────────────────────────────────────────────────
    dev = cts.add_device(cts.PREFIX + 's11seq', cts.PORT_BASE + 30)
    did = dev['id']
    try:
        sim = cts.add_simulation(
            did, 'seq', '3_80',
            # SEQUENCE 는 숫자 배열을 range 가 아니라 value 에 담는다
            [{'id': 'v1', 'policy': 'SEQUENCE', 'data_type': 'UI16AB',
              'value': [11, 22, 33], 'range': None, 'distribution': None}],
            interval=1)
        sid = sim['id']
        time.sleep(4)
        ctx.given('MODBUS 장비에 SEQUENCE value=[11,22,33] 주기 1초 → 3_80 을 등록하고 '
                  '(SEQUENCE 는 숫자 배열을 range 가 아니라 value 에 담는다) 4초 돌린 뒤, '
                  '레지스터 80 을 1초 간격으로 7회 읽는다')
        vals = cts.sample(did, 80, 7)
        seen = [v for v in vals if v is not None]
        ctx.check(set(seen) <= {11, 22, 33} and len(set(seen)) >= 3,
                  '목록에 없는 값은 나오지 않고, 세 값이 모두 등장한다. 목록을 차례로 돈다',
                  '%s (등장한 값 %s)' % (vals, sorted(set(seen))))

        # 목록을 즉시 편집한다
        st, _ = cts.api('/simulation/updateSequenceValues/%d' % sid, 'POST',
                        {'values': [77, 88]})
        ctx.given('돌고 있는 그 Simulation 에 POST /api/simulation/updateSequenceValues/{id} '
                  '{values: [77, 88]} 를 보낸다. 다시 등록하지 않고 목록만 바꾸는 경로다')
        ctx.check(200 <= st < 300, 'HTTP 200 으로 수용된다', st)
        time.sleep(4)
        vals = cts.sample(did, 80, 5)
        seen = [v for v in vals if v is not None]
        ctx.check(seen and set(seen) <= {77, 88},
                  '4초 뒤부터 새 목록 [77, 88] 의 값만 나온다. 옛 값 11/22/33 은 사라진다',
                  '%s (등장한 값 %s)' % (vals, sorted(set(seen))))

        # 화면의 즉시 값 편집 창(더블클릭)도 SEQUENCE 를 연다
        import cdp
        c = cdp.Chrome(width=1440, height=900, scale=1)
        try:
            c.goto(cts.BASE + '/simulations?device=%d' % did, wait=4)
            c.js('changeSimulationVal(%d)' % sid, wait=1.0)
            shown = c.js("$('#valModal').hasClass('show') && $('#valSeq').is(':visible') && $('#valResetBtn').is(':visible')")
            c.js("$('#valSeq').val('41, 42'); submitSimulationValue();", wait=2)
        finally:
            c.close()
        ctx.given('Value Simulations 화면에서 그 Simulation 의 즉시 값 편집 창을 열고(changeSimulationVal) 목록을 41, 42 로 저장한다')
        ctx.check(shown is True, '창이 열리고 Sequence values 칸과 Reset 단추가 보인다', shown)
        saved = cts.ok('/simulation/simulations/%d' % did)[0]['policies'][0]['value']
        ctx.check(saved == [41, 42], '저장된 목록이 [41, 42] 다', saved)

        # 즉시 편집도 편집기와 같은 검사를 거친다. UI16 에 담기지 않는 값은 거절하고 저장하지 않는다
        st, body = cts.api('/simulation/updateSequenceValues/%d' % sid, 'POST', {'values': [1, 70000]})
        ctx.given('UI16AB SEQUENCE 의 목록을 [1, 70000] 으로 즉시 편집한다(70000 은 UI16 에 담기지 않는다)')
        saved = cts.ok('/simulation/simulations/%d' % did)[0]['policies'][0]['value']
        ctx.check(st == 400 and saved == [41, 42],
                  '400 으로 거절하고 목록은 [41, 42] 그대로다', (st, body, saved))
    finally:
        cts.delete_device_tree(did)

    # ── 즉시 편집: STATIC 값, RANDOM 범위, 누적 초기화 ─────────────────
    dev = cts.add_device(cts.PREFIX + 's11edit', cts.PORT_BASE + 31)
    did = dev['id']
    try:
        st_sim = cts.add_simulation(did, 'st', '3_81',
                                    [cts.policy(kind='STATIC', value=100)], interval=1)
        rd_sim = cts.add_simulation(did, 'rd', '3_82',
                                    [cts.policy(kind='RANDOM', rng=[10, 20])], interval=1)
        ac_sim = cts.add_simulation(did, 'ac', '3_83',
                                    [cts.policy(kind='ACCUMULATE', rng=[1000, 1])],
                                    interval=1)
        time.sleep(4)

        ctx.given('MODBUS 장비에 주기 1초 Simulation 3건을 등록한다: STATIC value=100 → 3_81, '
                  'RANDOM range=[10,20] → 3_82, ACCUMULATE range=[1000,1] → 3_83. '
                  '4초 돌린 뒤 돌고 있는 상태에서 STATIC 값을 555 로 바꾼다 '
                  '(POST /api/simulation/updateStaticSimulationValue/{id}/555)')
        cts.ok('/simulation/updateStaticSimulationValue/%d/555' % st_sim['id'], 'POST')
        time.sleep(3)
        ctx.check(cts.holding(did, 81) == 555,
                  '3초 뒤 레지스터 81 이 555 다. 재등록 없이 값이 갈린다',
                  '%s (기대 555)' % cts.holding(did, 81))

        st, _ = cts.api('/simulation/updateSimulationRange/%d' % rd_sim['id'],
                        'POST', {'low': 900, 'high': 910})
        ctx.given('같은 장비의 RANDOM Simulation 범위를 [10,20] 에서 [900,910] 으로 바꾼다 '
                  '(POST /api/simulation/updateSimulationRange/{id} {low: 900, high: 910})')
        ctx.check(200 <= st < 300, 'HTTP 200 으로 수용된다', st)
        time.sleep(4)
        r = cts.sample(did, 82, 4)
        ctx.check(all(900 <= v <= 910 for v in r if v is not None),
                  '4회 샘플이 모두 새 범위 900~910 안이다. 옛 범위 10~20 값은 나오지 않는다',
                  '%s (최소 %s, 최대 %s)' % (r, min(r), max(r)))

        ctx.given('STATIC 값을 70000 으로, RANDOM 범위를 [900, 70000] 으로 즉시 편집한다(UI16AB 에 담기지 않는다)')
        st1, b1 = cts.api('/simulation/updateStaticSimulationValue/%d/70000' % st_sim['id'], 'POST')
        st2, b2 = cts.api('/simulation/updateSimulationRange/%d' % rd_sim['id'], 'POST', {'low': 900, 'high': 70000})
        stored = {s_['name']: s_['policies'][0] for s_ in cts.ok('/simulation/simulations/%d' % did)}
        ctx.check(st1 == 400 and st2 == 400 and stored['st']['value'] == 555 and stored['rd']['range'] == [900, 910],
                  '둘 다 400 으로 거절하고(편집기와 같은 문구) 저장된 값은 555, [900, 910] 그대로다',
                  (st1, b1, st2, b2, stored['st']['value'], stored['rd']['range']))

        high = cts.holding(did, 83)
        cts.ok('/simulation/resetAccumulation/%d' % ac_sim['id'], 'POST')
        time.sleep(3)
        low = cts.holding(did, 83)
        ctx.given('같은 장비의 ACCUMULATE Simulation 에 누적 초기화를 보낸다 '
                  '(POST /api/simulation/resetAccumulation/{id})')
        ctx.check(low is not None and low < high,
                  '쌓여 있던 값이 시작값 근처로 돌아간다. 장비를 다시 만들지 않고 누적을 되감는다',
                  '%s -> %s (감소 %s)' % (high, low, (high - low) if low is not None else '?'))

        # 편집기 저장(updateSimulation)은 본문의 device 에 id 만 싣는다. 혼자 쓰던 주기 그룹이 비워져 새로 만들어져도
        # 프로토콜을 아는 장비로 다시 시작해야 한다(예전에는 그 시뮬레이션이 조용히 멈췄다)
        ctx.given('STATIC Simulation(3_81) 을 편집기처럼 저장하며 주기를 1초 → 7초(이 장비에서 혼자인 주기)로, 값을 777 로 바꾼다 '
                  '(POST /api/simulation/updateSimulation, device 는 id 만)')
        body = dict(st_sim, interval=7, device={'id': did}, policies=[cts.policy(kind='STATIC', value=777)])
        cts.ok('/simulation/updateSimulation', 'POST', body)
        time.sleep(4)
        ctx.check(cts.holding(did, 81) == 777,
                  '새 주기 그룹에서도 값을 쓴다(첫 실행은 0~2초 지터 안)',
                  '%s (기대 777)' % cts.holding(did, 81))

        # 같은 장비에 같은 이름(대소문자만 다른 이름 포함)은 저장 전에 막는다. DB 의 UNIQUE 는 대소문자를 가리지 않는다
        dup = {'device': {'id': did}, 'name': 'ST', 'target': '3_90', 'interval': 1, 'enabled': 1, 'stopOnControl': 0,
               'policies': [cts.policy(kind='STATIC', value=1)]}
        v = cts.api('/simulation/validate', 'POST', dup)[1]
        st, body = cts.api('/simulation/addSimulation', 'PUT', dup)
        ctx.given('같은 장비에 이름 "ST"(이미 있는 "st" 와 대소문자만 다름)로 사전 검사와 등록을 해 본다')
        ctx.check(v.get('error') == 'Simulation name "ST" is already used on this device.' and st == 400,
                  '편집기 사전 검사(/simulation/validate)와 REST 등록이 같은 문구로 거절한다', (v, st, body))

        # 실행 주기는 1~3600초(화면 안내와 같은 범위)
        res = []
        for iv in (3600, 3601):
            b = dict(dup, name='IV%d' % iv, target='3_9%d' % (iv % 10), interval=iv)
            res.append((iv, cts.api('/simulation/validate', 'POST', b)[1].get('error')))
        bv = cts.ok('/simulation/batchValidate', 'POST', {'deviceId': did, 'simulations': [
            dict(dup, name='IVB', target='3_95', interval=3601)]})['simulations'][0]['error']
        ctx.given('Interval 3600·3601 로 사전 검사를, 3601 로 일괄 검사를 해 본다')
        ctx.check(res == [(3600, None), (3601, 'Interval must be a whole number from 1 to 3600 seconds.')]
                  and bv == 'interval must be <= 3600.',
                  '3600 은 받고 3601 은 거절한다(단건·일괄 모두)', (res, bv))
    finally:
        cts.delete_device_tree(did)

    # ── stopOnControl 음수 = 영구 정지 ─────────────────────────────────
    port = cts.PORT_BASE + 32
    dev = cts.add_device(cts.PREFIX + 's11perm', port,
                         settings=cts.modbus_settings(unit_id=UNIT))
    did = dev['id']
    try:
        sim = cts.add_simulation(did, 'perm', '3_84',
                                 [cts.policy(kind='ACCUMULATE', rng=[700, 1])],
                                 interval=1, stop_on_control=-1)
        sid = sim['id']
        time.sleep(4)
        ctx.given('MODBUS 장비(unitId=1)에 ACCUMULATE range=[700,1] 주기 1초 → 3_84 를 '
                  'stopOnControl=-1 (음수 = 영구 정지)로 등록하고 4초 돌린다')
        ctx.check(cts.ok('/simulation/getEnabled/%d' % sid) is True,
                  '제어를 받기 전에는 enabled 가 true 다', 'enabled=true')

        s = socket.create_connection(('127.0.0.1', port), 5)
        s.sendall(struct.pack('>HHHB', 1, 0, 6, UNIT) + struct.pack('>BHH', 6, 84, 4321))
        s.settimeout(5)
        try:
            s.recv(256)
        except Exception:
            pass
        s.close()
        time.sleep(3)

        ctx.given('Modbus FC6 으로 레지스터 84 에 4321 을 써서 제어를 수용시킨 뒤 3초 기다린다')
        ctx.check(cts.ok('/simulation/getEnabled/%d' % sid) is False,
                  'enabled 가 false 로 DB 에 기록된다. 재시작해도 꺼진 채로 남는다',
                  'enabled=false')
        after = cts.sample(did, 84, 4)
        ctx.check(len(set(after)) == 1,
                  '4회 샘플이 모두 같다. 꺼진 Simulation 은 더 이상 쓰지 않는다',
                  '%s (서로 다른 값 %d종)' % (after, len(set(after))))
        ctx.check(cts.locks(did) == [],
                  'locks 는 비어 있다. 영구 정지는 시간 만료가 있는 잠금이 아니라 '
                  'Simulation 자체를 끄는 것이다',
                  cts.locks(did))
    finally:
        cts.delete_device_tree(did)
