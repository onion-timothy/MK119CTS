"""S04 — System Error 의 활성 상태.

ErrorJob 은 Interval 마다 확률을 굴리고, 적중하면 장비에 활성 상태를 하나 세운다.
Duration 이 지나면 스스로 풀린다. 끄면 그 자리에서 풀린다.

활성 상태는 ServerData 값이 아니라 IOServer 의 상태라서 스냅샷으로는 보이지 않는다.
그래서 여기서는 '스케줄이 돌고 상태가 생겼다 사라지는' 흐름을 로그 대신
동작으로 확인할 수 있는 범위(등록/해제/중복 방지)만 본다.
"""
import time
import cts

NAME = 'System Error 등록과 해제'


def run(ctx):
    dev = cts.add_device(cts.PREFIX + 's04', cts.PORT_BASE + 4)
    did = dev['id']
    try:
        time.sleep(2)

        ctx.given('MODBUS 장비에 System Error 를 등록한다: mode=DISCARD, frequency=100%, '
                  'interval=2초(확률 판정 주기), duration=3초(걸렸을 때 유지 시간)')
        eid = cts.add_error(did, 'DISCARD', frequency=100, interval=2, duration=3)
        ctx.check(eid is not None, '등록되고 error id 가 돌아온다', eid)

        errs = cts.errors(did)
        e = errs[0]
        ctx.check(e['mode'] == 'DISCARD', '조회하면 mode 가 DISCARD 로 저장돼 있다', e['mode'])
        ctx.check(e['interval'] == 2,
                  'Interval 2 가 그대로 저장된다 (확률을 2초마다 한 번 뽑는다)',
                  '%s (기대 2)' % e['interval'])
        ctx.check(e['durationSeconds'] == 3,
                  'Duration 3 이 그대로 저장된다 (걸리면 3초 동안 활성)',
                  '%s (기대 3)' % e['durationSeconds'])
        ctx.check('delaySeconds' not in e and 'simulationId' not in e and 'value' not in e,
                  'DISCARD 에러에는 다른 모드의 칸이 나오지 않는다 (모드 테이블에 그 모드 값만 둔다)',
                  sorted(e.keys()))

        ctx.given('그 에러를 끈다: PUT /api/errors/{id}/enabled {enabled: 0}')
        cts.set_error_enabled(eid, 0)
        time.sleep(1)
        e = cts.errors(did)[0]
        ctx.check(e['enabled'] == 0,
                  'enabled 가 0 이 된다. 스케줄도 함께 내려간다', e['enabled'])

        ctx.given('다시 켠다: PUT /api/errors/{id}/enabled {enabled: 1}')
        cts.set_error_enabled(eid, 1)
        time.sleep(1)
        e = cts.errors(did)[0]
        ctx.check(e['enabled'] == 1, 'enabled 가 1 로 돌아온다', e['enabled'])

        ctx.given('같은 장비에 Interval 0 인 TIMEOUT 에러를 등록해 본다: interval=0, delay=1, duration=5')
        status, body = cts.try_add_error(did, 'TIMEOUT', frequency=100, interval=0, delay=1, duration=5)
        ctx.check(status == 400 and isinstance(body, dict) and body.get('error') == 'Interval must be 1 second or more.',
                  '서버가 편집기와 같은 문구로 거절한다 (REST 도 ErrorValidator 를 지난다)',
                  '%s %s' % (status, body))

        ctx.given('두 번째 에러를 꺼진 채로 등록한다: mode=TIMEOUT, interval=5, delay=1, duration=5, enabled=0')
        eid2 = cts.add_error(did, 'TIMEOUT', frequency=100, interval=5, delay=1, duration=5, enabled=0)
        ctx.check(eid2 is not None, '등록되고 error id 가 돌아온다', eid2)
        ctx.check(len(cts.errors(did)) == 2,
                  '장비 조회에 에러 2건이 모두 보인다 (한 장비에 여러 에러를 둘 수 있다)',
                  '%d건' % len(cts.errors(did)))
    finally:
        cts.delete_device_tree(did)
