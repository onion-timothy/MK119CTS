#!/bin/zsh
# 에러 검사 사례(src/test/resources/error-cases.json)를 화면 쪽 JS(cts-error-rules.js)로 돌린다.
# 같은 표를 서버는 ErrorValidatorTest 가 돌린다 — 둘 다 통과해야 화면과 서버가 같은 말을 한다.
# node 대신 JavaScriptCore(osascript -l JavaScript) 로 돈다.
ROOT="${0:A:h}/../MK119CommunicationTestSuite"
exec osascript -l JavaScript - "$ROOT" <<'JS'
ObjC.import('Foundation');
function run(argv) {
    const ROOT = argv[0];
    const read = p => $.NSString.stringWithContentsOfFileEncodingError(ROOT + '/' + p, $.NSUTF8StringEncoding, null).js;
    const window = {};
    (new Function('window', read('src/main/resources/static/js/cts-error-rules.js')))(window);
    const R = window.CtsErrorRules;

    const cases = JSON.parse(read('src/test/resources/error-cases.json')).cases;
    let failed = 0;
    const lines = [];
    cases.forEach(c => {
        const ctx = { protocol: c.protocol, simulations: c.simulations, existingMode: c.existingMode || null };
        const got = R.validate(R.formFromRow(c.row), ctx);
        if (got !== c.expect) {
            failed++;
            lines.push('FAIL ' + c.name + '\n  expect ' + JSON.stringify(c.expect) + '\n  got    ' + JSON.stringify(got));
        }
    });
    lines.push((cases.length - failed) + '/' + cases.length + ' passed');
    if (failed) throw new Error(lines.join('\n'));
    return lines.join('\n');
}
JS
