/**
 * 일괄 등록 엑셀의 Simulation 행.
 * 엑셀을 읽는 네 화면(Value Simulations·Devices 의 Upload, Simulation·Device 일괄 등록)이 같이 쓴다.
 * 화면마다 따로 읽다 보니 range 를 정수로 자르거나(parseInt), stopOnControl·read_only 를 빠뜨리는 곳이 생겼다.
 *
 *   CtsBatchRows.fromSheet(row)       엑셀 한 줄 → {deviceName?, name, target, interval, enabled, stopOnControl, readOnly, policies:[p]}
 *   CtsBatchRows.normalizeSequence(s) SEQUENCE 의 value 를 숫자 배열로
 *   CtsBatchRows.intervalError(s)     interval 검사
 *   CtsBatchRows.policyValueError(p)  정책별 값 검사(STATIC value, SEQUENCE value, RANDOM·ACCUMULATE range)
 *   CtsBatchRows.valueError(s)        interval + 정책 이름 + data_type 이름 + 값
 *   CtsBatchRows.readOnlyError(s, protocol)  Read only 칸(서버 SimulationTargetValidator.readOnlyError 와 같은 문구)
 *
 * 규칙과 문구는 서버 ApiController.simulationValueError 와 같다.
 */
(function (global) {
    const POLICIES = ['STATIC', 'SEQUENCE', 'RANDOM', 'ACCUMULATE'];

    function blank(v) {
        return v === undefined || v === null || String(v).trim() === '';
    }

    /** 숫자면 그 값, 아니면 null. "12" 같은 글자도 숫자로 본다(서버 num 과 같다) */
    function num(v) {
        if (blank(v)) return null;
        const n = Number(String(v).trim());
        return Number.isFinite(n) ? n : null;
    }

    /**
     * "215,225", "[215, 225]", "1.5, 9.5" → 숫자 배열. 숫자가 아닌 조각은 글자 그대로 두어 검사가 알리게 한다
     * (숫자로 바꾸지 못한 것을 조용히 null·NaN 으로 만들면 검사를 통과해 버린다).
     */
    function parseList(v) {
        if (Array.isArray(v)) return v;
        return String(v).replace(/^\s*\[|\]\s*$/g, '').split(',')
            .map(x => x.trim())
            .map(x => (x !== '' && Number.isFinite(Number(x))) ? Number(x) : x);
    }

    function normalizeSequence(s) {
        const p = (s.policies && s.policies[0]) || {};
        if (String(p.policy) !== 'SEQUENCE' || Array.isArray(p.value) || p.value === undefined || p.value === null) return s;
        const parts = String(p.value).replace(/^\s*\[|\]\s*$/g, '').split(',').map(x => x.trim()).filter(x => x !== '');
        if (parts.length && parts.every(x => Number.isFinite(Number(x)))) p.value = parts.map(Number);
        return s;
    }

    function fromSheet(r) {
        const p = {};
        ['id', 'policy', 'data_type', 'value'].forEach(k => { if (k in r && r[k] !== null) p[k] = r[k]; });
        if (!blank(r.range)) p.range = parseList(r.range);
        const s = {
            name: r.name,
            target: r.target,
            interval: r.interval,
            enabled: r.enabled,
            // stopOnControl 은 Simulation 의 최상위 필드다. policies 안에 넣으면 서버가 읽지 않는다
            stopOnControl: r.stopOnControl,
            // 엑셀 열 read_only(비우면 0). OPC UA 장비에만 뜻이 있다
            readOnly: r.read_only,
            policies: [p]
        };
        if ('deviceName' in r) s.deviceName = r.deviceName;
        return normalizeSequence(s);
    }

    function intervalError(s) {
        const interval = num(s.interval);
        if (interval === null) return 'interval must be a number.';
        if (interval < 1) return 'interval must be >= 1.';
        if (interval > 3600) return 'interval must be <= 3600.';
        if (!Number.isInteger(interval)) return 'interval must be a whole number.';
        return null;
    }

    function policyValueError(p) {
        const policy = String(p.policy);
        if (policy === 'STATIC') {
            if (num(p.value) === null) return "STATIC policy requires a numeric 'value'.";
        } else if (policy === 'SEQUENCE') {
            if (!Array.isArray(p.value) || p.value.length === 0 || !p.value.every(v => num(v) !== null)) {
                return "SEQUENCE policy requires 'value' as a non-empty array of numbers.";
            }
        } else {
            // RANDOM: range[0]=low range[1]=high, ACCUMULATE: range[0]=start range[1]=step
            if (!Array.isArray(p.range) || p.range.length < 2) return policy + " policy requires 'range' with 2 numbers.";
            const lo = num(p.range[0]), hi = num(p.range[1]);
            if (lo === null || hi === null) return policy + " policy 'range' must be numeric.";
            if (policy === 'RANDOM' && lo > hi) return "RANDOM policy 'range' low must be <= high.";
        }
        return null;
    }

    function valueError(s) {
        const interval = intervalError(s);
        if (interval) return interval;
        const p = (s.policies && s.policies[0]) || {};
        if (blank(p.policy)) return 'Missing policy.';
        if (POLICIES.indexOf(String(p.policy)) < 0) return 'Invalid policy: ' + p.policy;
        if (!blank(p.data_type) && global.CtsDataTypes && CtsDataTypes.ALL.indexOf(String(p.data_type)) < 0) {
            return 'Invalid data_type: ' + p.data_type;
        }
        return policyValueError(p);
    }

    function readOnlyError(s, protocol) {
        if (blank(s.readOnly)) return null;
        const r = num(s.readOnly);
        if (r !== 0 && r !== 1) return 'Read only must be 0 or 1.';
        if (r === 1 && protocol && protocol !== 'OPC_UA') return 'Read only applies to OPC UA devices only.';
        return null;
    }

    global.CtsBatchRows = { POLICIES, fromSheet, normalizeSequence, intervalError, policyValueError, valueError, readOnlyError, parseList };
})(window);
