"""S29 — 에러 REST 검사와 다른 장비로 Deploy.

에러는 /api/errors 로 다룬다. 만들기·고치기는 편집기와 같은 검사(ErrorValidator)를 지난다.
Deploy 는 고른 에러를 같은 프로토콜 장비에 만들고, 값 에러는 대상 장비에서 같은 이름의 시뮬레이션을 찾는다.
하나라도 걸리면 어느 장비에도 만들지 않는다(docs/BULK_ATOMICITY_PLAN.md §3).
설계: docs/ERROR_SCHEMA_REDESIGN.md
"""
import cts

NAME = '에러 REST 검사와 Deploy'


def run(ctx):
    a = cts.add_device(cts.PREFIX + 's29a', cts.PORT_BASE + 290, enabled=0)['id']
    b = cts.add_device(cts.PREFIX + 's29b', cts.PORT_BASE + 291, enabled=0)['id']
    c = cts.add_device(cts.PREFIX + 's29c', cts.PORT_BASE + 292, enabled=0)['id']
    try:
        sim_a = cts.add_simulation(a, 'v', '3_10', [cts.policy(kind='STATIC', value=1)], interval=60)
        cts.add_simulation(b, 'v', '3_20', [cts.policy(kind='STATIC', value=1)], interval=60)
        cts.add_simulation(c, 'other', '3_30', [cts.policy(kind='STATIC', value=1)], interval=60)

        # ── REST 검사 ────────────────────────────────────────────────
        ctx.given('꺼진 MODBUS 장비 A 에 DISCARD 에러를 만들며 TIMEOUT 의 칸 delaySeconds 를 같이 보낸다')
        status, body = cts.try_add_error(a, 'DISCARD', interval=10, duration=5, delay=2)
        ctx.check(status == 400 and body.get('error') == 'Field "delaySeconds" does not apply to DISCARD errors.',
                  '그 모드에 없는 칸은 조용히 버리지 않고 거절한다', '%s %s' % (status, body))

        ctx.given('A 에 DISCARD(duration 5) 와 SIMULATION(시뮬레이션 v, value 99, hold 10) 을 만든다')
        e1 = cts.add_error(a, 'DISCARD', frequency=30, interval=10, duration=5)
        e2 = cts.add_error(a, 'SIMULATION', frequency=20, interval=10, simulation_id=sim_a['id'], value=99, hold=10)
        listed = cts.errors(a)
        sim_row = [e for e in listed if e['id'] == e2][0]
        ctx.check(sim_row.get('simulationName') == 'v' and sim_row.get('target') == '3_10'
                  and sim_row.get('value') == 99 and sim_row.get('holdSeconds') == 10
                  and 'durationSeconds' not in sim_row,
                  '목록의 SIMULATION 에러는 시뮬레이션 이름·target·value·holdSeconds 를 갖고 시스템 에러 칸은 없다',
                  sim_row)

        ctx.given('DISCARD 에러의 mode 를 TIMEOUT 으로 바꿔 고쳐 본다: PUT /api/errors/{id}')
        status, body = cts.api('/errors/%d' % e1, 'PUT',
                               {'mode': 'TIMEOUT', 'frequency': 30, 'interval': 10,
                                'durationSeconds': 5, 'delaySeconds': 1})
        ctx.check(status == 400 and body.get('error') == 'The mode of an error cannot be changed.',
                  '모드는 저장한 뒤 바꿀 수 없다 (모드마다 테이블이 다르다)', '%s %s' % (status, body))

        # ── Deploy ──────────────────────────────────────────────────
        ctx.given('A 의 두 에러를 B(시뮬레이션 v 있음)와 C(시뮬레이션 v 없음)로 deploy 한다: POST /api/errors/deploy')
        st, body = cts.api('/errors/deploy', 'POST', {'errorIds': [e1, e2], 'targetDeviceIds': [b, c]})
        ctx.check(st == 400 and len(body.get('problems', [])) == 1
                  and 'Simulation "v" does not exist on this device.' in body['problems'][0]
                  and cts.errors(b) == [] and cts.errors(c) == [],
                  'C 에는 같은 이름의 시뮬레이션이 없어 전체를 거절하고, B 에도 만들지 않는다(all-or-nothing)', (st, body))

        ctx.given('C 를 빼고 B 에만 deploy 한다')
        res = cts.ok('/errors/deploy', 'POST', {'errorIds': [e1, e2], 'targetDeviceIds': [b]})
        ctx.check(len(res['created']) == 2, 'B 에 둘이 만들어진다', '%d개: %s' % (len(res['created']), res['created']))
        copied = [e for e in cts.errors(b) if e['mode'] == 'SIMULATION']
        ctx.check(len(copied) == 1 and copied[0]['target'] == '3_20' and copied[0]['value'] == 99,
                  'B 의 SIMULATION 에러는 B 자신의 시뮬레이션 v(3_20)를 가리킨다', copied)
    finally:
        for d in (a, b, c):
            cts.delete_device_tree(d)
