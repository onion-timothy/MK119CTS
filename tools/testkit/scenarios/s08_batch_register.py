"""S08 — 일괄 등록 화면의 검증.

templates/ 의 엑셀을 실제로 올려 화면이 몇 건을 통과시키는지 본다.
Register 는 누르지 않는다. 검증까지만 보는 것이 목적이고, 누르면 운영 DB 에
장비가 들어간다.

헤드리스라 파일 선택 창을 띄울 수 없지만, CDP 의 DOM.setFileInputFiles 로
input[type=file] 에 파일을 직접 꽂을 수 있다.
"""
import json
import socket
import time
import os
import cts

NAME = '일괄 등록 엑셀 검증'

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TPL = os.path.join(HERE, 'templates')


def _upload(c, path):
    doc = c.call('DOM.getDocument')['root']['nodeId']
    node = c.call('DOM.querySelector', nodeId=doc, selector='#excelFile')['nodeId']
    c.call('DOM.setFileInputFiles', files=[path], nodeId=node)
    c.js("$('#excelFile').trigger('change');", wait=3.0)


def run(ctx):
    try:
        import cdp
    except ImportError:
        ctx.check(False, 'cdp 모듈을 찾을 수 없다')
        return

    dev_xlsx = os.path.join(TPL, 'batch_devices.xlsx')
    sim_xlsx = os.path.join(TPL, 'batch_simulations.xlsx')
    if not (os.path.exists(dev_xlsx) and os.path.exists(sim_xlsx)):
        ctx.check(False, '템플릿이 없다. templates/make_templates.py 를 먼저 실행한다')
        return

    # 시뮬레이션 일괄 추가는 대상 장비가 있어야 한다
    dev = cts.add_device(cts.PREFIX + 's08', cts.PORT_BASE + 8)
    did = dev['id']
    c = cdp.Chrome(width=1500, height=1000)
    try:
        c.goto(cts.BASE + '/devices/batch?group=1', wait=4)
        _upload(c, dev_xlsx)
        ctx.given('헤드리스 Chrome 으로 /devices/batch 를 열고, templates/batch_devices.xlsx '
                  '(1번 시트 장비 5행, 2번 시트 시뮬레이션 10행) 를 CDP 의 DOM.setFileInputFiles 로 '
                  '파일 입력에 꽂아 change 를 발생시킨다. 마지막 장비 ups_snmp_01 은 '
                  'snmpVersion=3 으로 일부러 틀려 두었다 (지원 범위는 0~1)')
        n_dev = c.js('devices.length')
        n_bad = c.js('devices.filter(d => d.error).length')
        n_sim = c.js('simulations.length')
        n_sim_bad = c.js('simulations.filter(s => s.error).length')
        ctx.check(n_dev == 5, '장비 시트의 5행을 모두 읽어 표에 올린다', '%s행 (기대 5)' % n_dev)
        ctx.check(n_sim == 10, '시뮬레이션 시트의 10행을 모두 읽어 표에 올린다',
                  '%s행 (기대 10)' % n_sim)
        ctx.check(n_bad == 1,
                  '일부러 틀려 둔 1행만 오류로 잡고 나머지 4행은 통과시킨다. '
                  '오류 메시지가 어느 항목이 왜 틀렸는지 알려 준다',
                  c.js("JSON.stringify(devices.filter(d=>d.error).map(d=>[d.name,d.error]))"))
        ctx.check(n_sim_bad == 0,
                  '시뮬레이션 10행에는 오류가 없다 (deviceName 이 같은 파일의 장비를 가리킨다)',
                  '오류 %s행' % n_sim_bad)

        c.goto(cts.BASE + '/simulations/batch?device=%d' % did, wait=4)
        _upload(c, sim_xlsx)
        ctx.given('이미 등록된 장비에 시뮬레이션만 추가하는 화면(/simulations/batch?device=...)을 열고 '
                  'templates/batch_simulations.xlsx (8행, deviceName 열 없음) 를 꽂는다')
        n = c.js('simulations.length')
        bad = c.js('simulations.filter(s => s.error).length')
        ctx.check(n == 8, '8행을 모두 읽어 표에 올린다', '%s행 (기대 8)' % n)
        ctx.check(bad == 0,
                  '8행 모두 통과한다. 정책별 필수값(STATIC 의 value, RANDOM 의 range 등)이 '
                  '모두 채워져 있다',
                  c.js("JSON.stringify(simulations.filter(s=>s.error).map(s=>[s.name,s.error]))"))

        # 엑셀 행을 읽는 규칙은 네 화면이 같다(js/cts-batch-rows.js). Devices 화면의 Upload 와 일괄 등록 화면에서 본다
        for page, selector in (('/devices/batch?group=1', '#excelFile'), ('/devices?group=1', '#excel')):
            c.goto(cts.BASE + page, wait=4)
            c.js(_SHEET % selector, wait=4)
            rows = json.loads(c.js(_REPORT) or 'null')
            ctx.given('%s 에서 엑셀을 올린다(장비 1대 + Simulation 4행: range "1.5,9.5"·stopOnControl 7, '
                      'range "[215,225]", range "abc,5", MODBUS 에 read_only 1)' % page.split('?')[0])
            ctx.check(rows == _EXPECT,
                      '소수·괄호 range 는 숫자로 읽고 stopOnControl 을 지킨다. 숫자가 아닌 range 와 '
                      'OPC UA 가 아닌 장비의 read_only 1 은 오류로 잡는다',
                      rows)

        # 서버: Simulation 일괄 등록의 read_only 가 저장된다
        ua = cts.add_device(cts.PREFIX + 's08ua', cts.PORT_BASE + 9, protocol='OPC_UA', transport='TCP',
                            settings={'endpointPath': '/cts', 'maxSessions': '10', 'historySize': '10'})
        try:
            row = {'name': 'RO', 'target': 'ns=2;s=RO', 'interval': 1, 'enabled': 1, 'stopOnControl': 0, 'readOnly': 1,
                   'policies': [cts.policy(kind='STATIC', data_type='FP64HA', value=3)]}
            cts.ok('/simulation/batchInsert', 'POST', {'deviceId': ua['id'], 'simulations': [row]})
            saved = [(x['name'], x.get('readOnly')) for x in cts.ok('/simulation/simulations/%d' % ua['id'])]
            ctx.given('OPC UA 장비에 POST /api/simulation/batchInsert 로 readOnly 1 인 Simulation 을 등록한다')
            ctx.check(saved == [('RO', 1)], 'Read only 가 1 로 저장된다', saved)
        finally:
            cts.delete_device_tree(ua['id'])
        check_all_or_nothing(ctx, did)
    finally:
        c.close()
        cts.delete_device_tree(did)


def _port_open(port):
    try:
        socket.create_connection(('127.0.0.1', port), 1).close()
        return True
    except OSError:
        return False


def _device_ids(names):
    return [d['id'] for d in cts.ok('/device/devices') if d['name'] in names]


def check_all_or_nothing(ctx, did):
    """일괄 등록은 all-or-nothing 이다. 하나라도 걸리면 아무것도 넣지 않는다(docs/BULK_ATOMICITY_PLAN.md §3)"""
    a, b = cts.PREFIX + 's08aon_a', cts.PREFIX + 's08aon_b'
    good = [dict(cts.device_body(a, cts.PORT_BASE + 10), communicationSettings=cts.modbus_settings())]
    sim = {'deviceName': a, 'name': 'v', 'target': '3_1', 'interval': 1, 'enabled': 1, 'stopOnControl': 0,
           'policies': [cts.policy(kind='STATIC', value=1)]}
    made = []
    try:
        ctx.given('장비 일괄 등록에 정상 장비 %s 와, 포트가 70000 인 장비 %s 를 함께 넣는다' % (a, b))
        bad = dict(cts.device_body(b, 70000), communicationSettings=cts.modbus_settings())
        st, body = cts.api('/device/batchInsert', 'POST', {'groupId': 1, 'devices': good + [bad], 'simulations': [sim]})
        made += _device_ids([a, b])
        ctx.check(st == 400 and isinstance(body, dict) and body.get('error') == 'Nothing was saved. 1 problem(s).'
                  and body.get('problems') == ['device %s: Invalid port range.' % b] and not made,
                  '400 {error, problems} 로 거절하고 정상 장비도 만들지 않는다', (st, body, made))

        # 검사를 통과하지만 DB 가 거절하는 행: 255자를 넘는 장비 이름(devices.name 은 255자)
        long_name = cts.PREFIX + 'x' * 300
        ctx.given('검사는 통과하지만 DB 가 거절하는 행(300자 이름)을 정상 장비 뒤에 둔다')
        longrow = dict(cts.device_body(long_name, cts.PORT_BASE + 11), communicationSettings=cts.modbus_settings())
        v = cts.ok('/device/batchValidate', 'POST', {'devices': good + [longrow], 'simulations': [sim]})
        st, body = cts.api('/device/batchInsert', 'POST', {'groupId': 1, 'devices': good + [longrow], 'simulations': [sim]})
        made += _device_ids([a, long_name])
        time.sleep(1)
        ctx.check([r.get('error') for r in v['devices']] == [None, None]
                  and st == 400 and body.get('problems') == ["The database refused the change: Data too long for column 'name' at row 1"]
                  and not made
                  and not _port_open(cts.PORT_BASE + 10),
                  '검사는 통과했지만 저장이 실패하면 전부 되돌린다. 앞 장비도 없고 포트도 열리지 않는다. 문구는 드라이버 문구의 첫 줄만(SQL 문 없이)',
                  (st, body, made))

        ctx.given('Simulation 일괄 등록(기존 장비 %d)에 정상 행과 UI16 에 담기지 않는 값(70000) 행을 함께 넣는다' % did)
        rows = [dict(sim, name='ok1', target='3_101'), dict(sim, name='bad', target='3_102',
                                                         policies=[cts.policy(kind='STATIC', value=70000)])]
        before = len(cts.ok('/simulation/simulations/%d' % did))
        st, body = cts.api('/simulation/batchInsert', 'POST', {'deviceId': did, 'simulations': rows})
        after = len(cts.ok('/simulation/simulations/%d' % did))
        ctx.check(st == 400 and len(body.get('problems', [])) == 1 and body['problems'][0].startswith('simulation bad:')
                  and after == before,
                  '400 으로 거절하고 정상 행도 넣지 않는다', (st, body, before, after))

        ctx.given('Error 일괄 등록에 정상 DISCARD 행과 Frequency 200 인 행을 함께 넣는다')
        erow = {'mode': 'DISCARD', 'frequency': 100, 'interval': 5, 'enabled': 1, 'durationSeconds': 3}
        before = len(cts.ok('/errors?device=%d' % did))
        st, body = cts.api('/errors/batch', 'POST', {'deviceId': did, 'errors': [erow, dict(erow, frequency=200)]})
        after = len(cts.ok('/errors?device=%d' % did))
        ctx.check(st == 400 and len(body.get('problems', [])) == 1 and body['problems'][0].startswith('error #2 (DISCARD):')
                  and after == before,
                  '400 으로 거절하고 정상 행도 넣지 않는다', (st, body, before, after))

        ctx.given('같은 Error 일괄 등록에서 틀린 행을 빼고 다시 넣는다')
        res = cts.ok('/errors/batch', 'POST', {'deviceId': did, 'errors': [erow]})
        ctx.check(len(res.get('created', [])) == 1 and 'failures' not in res, '정상 행 하나가 들어간다', res)
    finally:
        for i in set(made + _device_ids([a, b])):
            cts.delete_device_tree(i)


# 장비 일괄 등록 엑셀을 페이지 안에서 SheetJS 로 만들어 파일 입력(%s)에 꽂는다
_SHEET = r"""
(function(){
  const wb = XLSX.utils.book_new();
  XLSX.utils.book_append_sheet(wb, XLSX.utils.json_to_sheet([{name:'ZZTMP_s08x', host:'0.0.0.0', transport:'TCP', port:15998,
      protocol:'MODBUS', communicationSettings: JSON.stringify({unitId:'1', packetType:'1', registers:'1000'}), enabled:0}]), 'devices');
  XLSX.utils.book_append_sheet(wb, XLSX.utils.json_to_sheet([
      {deviceName:'ZZTMP_s08x', name:'R1', target:'3_0', policy:'RANDOM', data_type:'FP32AD', range:'1.5,9.5', interval:1, enabled:1, stopOnControl:7},
      {deviceName:'ZZTMP_s08x', name:'R2', target:'3_2', policy:'RANDOM', data_type:'FP32AD', range:'[215,225]', interval:1, enabled:1},
      {deviceName:'ZZTMP_s08x', name:'R3', target:'3_4', policy:'RANDOM', data_type:'FP32AD', range:'abc,5', interval:1, enabled:1},
      {deviceName:'ZZTMP_s08x', name:'R4', target:'3_6', policy:'STATIC', data_type:'UI16AB', value:1, interval:1, enabled:1, read_only:1}]), 'simulations');
  const out = XLSX.write(wb, {type:'array', bookType:'xlsx'});
  const dt = new DataTransfer(); dt.items.add(new File([out], 't.xlsx'));
  const input = document.querySelector('%s'); input.files = dt.files; $(input).trigger('change');
})()"""
_REPORT = ("JSON.stringify(simulations.map(s => [s.name, s.policies[0].range || null, "
           "s.stopOnControl === undefined ? null : s.stopOnControl, simError(s)]))")
_EXPECT = [['R1', [1.5, 9.5], 7, None], ['R2', [215, 225], None, None],
           ['R3', ['abc', 5], None, "RANDOM policy 'range' must be numeric."],
           ['R4', None, None, 'Read only applies to OPC UA devices only.']]
