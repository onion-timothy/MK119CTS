"""S31 — 여러 건 삭제·켜기/끄기와 그룹 삭제는 all-or-nothing 이다.

목록 화면에서 여러 행을 골라 지우거나 켜고 끄면 요청 하나로 보내고, 서버는 한 트랜잭션으로 처리한다.
하나라도 걸리면(없는 id, 실행 중인 Plan, 장비가 쓰는 정의 등) 아무것도 바꾸지 않고 400 {error, problems} 를 돌려준다.
그룹 삭제는 하위 그룹·장비까지 한 트랜잭션이다. 설계: docs/BULK_ATOMICITY_PLAN.md §3
"""
import socket
import time
import cts

NAME = '여러 건 작업과 그룹 삭제'

MISSING = 99999999


def _port_open(port):
    try:
        socket.create_connection(('127.0.0.1', port), 1).close()
        return True
    except OSError:
        return False


def _refused(st, body, n=1):
    return st == 400 and isinstance(body, dict) and body.get('error') == 'Nothing was saved. %d problem(s).' % n


def run(ctx):
    p1, p2 = cts.PORT_BASE + 15, cts.PORT_BASE + 16
    d1 = cts.add_device(cts.PREFIX + 's31a', p1)['id']
    d2 = cts.add_device(cts.PREFIX + 's31b', p2)['id']
    made = [d1, d2]
    try:
        time.sleep(2)
        # ── 장비 ──────────────────────────────────────────────────────
        ctx.given('장비 두 대와 없는 id 하나를 함께 지운다 (POST /api/device/bulk/delete {ids})')
        st, body = cts.api('/device/bulk/delete', 'POST', {'ids': [d1, d2, MISSING]})
        alive = [d['id'] for d in cts.ok('/device/devices') if d['id'] in (d1, d2)]
        ctx.check(_refused(st, body) and body['problems'] == ['Device %d does not exist.' % MISSING]
                  and sorted(alive) == sorted([d1, d2]) and _port_open(p1),
                  '400 으로 거절하고 두 장비는 그대로다(포트도 열려 있다)', (st, body, alive))

        ctx.given('두 장비를 끄며 하나는 enabled 2(틀린 값)로 보낸다 (POST /api/device/bulk/enabled {items})')
        st, body = cts.api('/device/bulk/enabled', 'POST', {'items': [{'id': d1, 'enabled': 0}, {'id': d2, 'enabled': 2}]})
        ctx.check(_refused(st, body) and body['problems'] == ['Device %d: Enabled must be 0 or 1.' % d2]
                  and cts.ok('/device/getEnabled/%d' % d1) is True,
                  '400 으로 거절하고 첫 장비도 켜진 채다', (st, body))

        ctx.given('두 장비를 끈다')
        cts.ok('/device/bulk/enabled', 'POST', {'items': [{'id': d1, 'enabled': 0}, {'id': d2, 'enabled': 0}]})
        time.sleep(2)
        ctx.check(cts.ok('/device/getEnabled/%d' % d1) is False and cts.ok('/device/getEnabled/%d' % d2) is False
                  and not _port_open(p1) and not _port_open(p2),
                  '둘 다 꺼지고 포트가 닫힌다(장비를 내리는 일은 커밋 뒤에 한다)', (p1, p2))
        cts.ok('/device/bulk/enabled', 'POST', {'items': [{'id': d1, 'enabled': 1}]})
        time.sleep(2)
        ctx.check(_port_open(p1), '다시 켜면 포트가 열린다', p1)

        # ── Simulation ───────────────────────────────────────────────
        s1 = cts.add_simulation(d1, 'a', '3_1', [cts.policy(kind='STATIC', value=1)])['id']
        s2 = cts.add_simulation(d1, 'b', '3_2', [cts.policy(kind='STATIC', value=2)])['id']
        e1 = cts.add_error(d1, 'SIMULATION', frequency=10, interval=30, simulation_id=s1, value=9, hold=3)
        ctx.given('Simulation 둘(a 에는 값 에러가 걸려 있다)과 없는 id 를 함께 지운다 (POST /api/simulation/bulk/delete)')
        st, body = cts.api('/simulation/bulk/delete', 'POST', {'ids': [s1, s2, MISSING]})
        left = sorted(s['id'] for s in cts.ok('/simulation/simulations/%d' % d1))
        ctx.check(_refused(st, body) and left == sorted([s1, s2]), '400 으로 거절하고 둘 다 남는다', (st, body, left))

        ctx.given('두 Simulation 을 끈다 (POST /api/simulation/bulk/enabled)')
        cts.ok('/simulation/bulk/enabled', 'POST', {'items': [{'id': s1, 'enabled': 0}, {'id': s2, 'enabled': 0}]})
        flags = sorted(s['enabled'] for s in cts.ok('/simulation/simulations/%d' % d1))
        ctx.check(flags == [0, 0], '둘 다 꺼진다', flags)

        ctx.given('두 Simulation 을 지운다')
        cts.ok('/simulation/bulk/delete', 'POST', {'ids': [s1, s2]})
        ctx.check(cts.ok('/simulation/simulations/%d' % d1) == [] and cts.errors(d1) == [],
                  '둘 다 지워지고 a 를 가리키던 값 에러도 함께 지워진다', cts.errors(d1))

        # ── Error ────────────────────────────────────────────────────
        e1 = cts.add_error(d1, 'DISCARD', frequency=10, interval=30, duration=5)
        e2 = cts.add_error(d1, 'TIMEOUT', frequency=10, interval=30, duration=5, delay=1)
        ctx.given('에러 둘과 없는 id 를 함께 지운다 (POST /api/errors/bulk/delete)')
        st, body = cts.api('/errors/bulk/delete', 'POST', {'ids': [e1, e2, MISSING]})
        ctx.check(_refused(st, body) and len(cts.errors(d1)) == 2, '400 으로 거절하고 둘 다 남는다', (st, body))
        cts.ok('/errors/bulk/enabled', 'POST', {'items': [{'id': e1, 'enabled': 0}, {'id': e2, 'enabled': 0}]})
        flags = sorted(e['enabled'] for e in cts.errors(d1))
        ctx.check(flags == [0, 0], '에러 둘을 끄면 둘 다 꺼진다 (POST /api/errors/bulk/enabled)', flags)
        cts.ok('/errors/bulk/delete', 'POST', {'ids': [e1, e2]})
        ctx.check(cts.errors(d1) == [], '에러 둘을 지우면 둘 다 지워진다', cts.errors(d1))

        # ── Test Plan ────────────────────────────────────────────────
        plans = []
        for n in ('s31p1', 's31p2'):
            st, body = cts.api('/testplans', 'POST', {'name': cts.PREFIX + n, 'actions': [
                {'deviceId': d1, 'target': '3_5', 'value': 1, 'dataType': 'UI16AB', 'atSeconds': 0, 'lockSeconds': 1}]})
            plans.append(body['plan']['id'])
        ctx.given('Plan 둘과 없는 id 를 함께 지운다 (POST /api/testplans/bulk/delete)')
        st, body = cts.api('/testplans/bulk/delete', 'POST', {'ids': plans + [MISSING]})
        names = [p['name'] for p in cts.ok('/testplans')]
        ctx.check(_refused(st, body) and all(cts.PREFIX + n in names for n in ('s31p1', 's31p2')),
                  '400 으로 거절하고 둘 다 남는다', (st, body))
        cts.ok('/testplans/bulk/delete', 'POST', {'ids': plans})
        names = [p['name'] for p in cts.ok('/testplans')]
        ctx.check(not any(n.startswith(cts.PREFIX + 's31p') for n in names), 'Plan 둘을 지우면 둘 다 지워진다', names)

        # ── Protocol 정의 ────────────────────────────────────────────
        used = cts.add_definition(cts.PREFIX + 's31used')
        free = cts.add_definition(cts.PREFIX + 's31free')
        gen = cts.add_device(cts.PREFIX + 's31gen', cts.PORT_BASE + 17, protocol='GENERIC',
                             settings=cts.generic_settings(used), enabled=0)['id']
        made.append(gen)
        ctx.given('쓰는 장비가 있는 정의와 없는 정의를 함께 지운다 (POST /api/protocols/bulk/delete)')
        st, body = cts.api('/protocols/bulk/delete', 'POST', {'ids': [free, used]})
        left = [d['id'] for d in cts.ok('/protocols') if d['id'] in (free, used)]
        ctx.check(_refused(st, body) and 'is used by 1 device' in body['problems'][0] and sorted(left) == sorted([free, used]),
                  '400 으로 거절하고 쓰지 않는 정의도 지우지 않는다', (st, body, left))
        cts.delete_device_tree(gen)
        made.remove(gen)
        cts.ok('/protocols/bulk/delete', 'POST', {'ids': [free, used]})
        left = [d['id'] for d in cts.ok('/protocols') if d['id'] in (free, used)]
        ctx.check(left == [], '장비를 지운 뒤에는 둘 다 지워진다', left)

        # ── 그룹 삭제 ────────────────────────────────────────────────
        g = cts.ok('/group/addGroup', 'PUT', {'name': cts.PREFIX + 's31grp', 'parentId': 1})['id']
        g2 = cts.ok('/group/addGroup', 'PUT', {'name': 'inner', 'parentId': g})['id']
        gd = cts.add_device(cts.PREFIX + 's31grpdev', cts.PORT_BASE + 18, group_id=g2)['id']
        made.append(gd)
        cts.add_simulation(gd, 'v', '3_1', [cts.policy(kind='STATIC', value=1)])
        time.sleep(2)
        ctx.given('그룹 > 하위 그룹 > 장비(Simulation 하나)를 만들고 위 그룹을 지운다 (DELETE /api/group/deleteGroup/{id})')
        cts.ok('/group/deleteGroup/%d' % g, 'DELETE')
        time.sleep(1)
        tree = [n['id'] for n in cts.ok('/group/groups/treeData')]
        ctx.check('g_%d' % g not in tree and 'g_%d' % g2 not in tree
                  and gd not in [d['id'] for d in cts.ok('/device/devices')] and not _port_open(cts.PORT_BASE + 18),
                  '하위 그룹과 장비까지 지워지고 장비 포트도 닫힌다', tree)
        made.remove(gd)
        st, body = cts.api('/group/deleteGroup/1', 'DELETE')
        ctx.check(_refused(st, body) and body['problems'] == ['ROOT cannot be deleted.'], 'ROOT 는 지울 수 없다', (st, body))

        # ── 화면: Devices 의 Toggle ───────────────────────────────────
        import cdp
        c = cdp.Chrome(width=1440, height=900, scale=1)
        try:
            c.goto(cts.BASE + '/devices?group=1', wait=4)
            c.js("window.confirm = () => true; devicesTable.deselectRow();"
                 "devicesTable.getRows().filter(r => [%d, %d].includes(r.getData().id)).forEach(r => r.select());"
                 "toggleSelectedDevices();" % (d1, d2), wait=4)
        finally:
            c.close()
        ctx.given('Devices 화면에서 두 장비(하나는 켜짐, 하나는 꺼짐)를 골라 Toggle 한다')
        ctx.check(cts.ok('/device/getEnabled/%d' % d1) is False and cts.ok('/device/getEnabled/%d' % d2) is True,
                  '각자 반대로 바뀐다(요청 하나)', (cts.ok('/device/getEnabled/%d' % d1), cts.ok('/device/getEnabled/%d' % d2)))
    finally:
        for d in made:
            cts.delete_device_tree(d)
        for p in (cts.api('/testplans')[1] or []):
            if isinstance(p, dict) and str(p.get('name', '')).startswith(cts.PREFIX + 's31'):
                cts.api('/testplans/%d' % p['id'], 'DELETE')
        for d in (cts.api('/protocols')[1] or []):
            if isinstance(d, dict) and str(d.get('name', '')).startswith(cts.PREFIX + 's31'):
                cts.api('/protocols/%d' % d['id'], 'DELETE')
        for n in (cts.api('/group/groups/treeData')[1] or []):
            if isinstance(n, dict) and n.get('text') == cts.PREFIX + 's31grp':
                cts.api('/group/deleteGroup/%s' % n['id'][2:], 'DELETE')
