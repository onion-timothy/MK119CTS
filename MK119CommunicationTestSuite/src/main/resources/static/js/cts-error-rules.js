/*
 * 에러 검사 규칙 — 에러 편집기·일괄 등록이 같이 쓴다.
 * 서버 db/service/ErrorValidator 와 문구·검사 순서까지 같다. 공용 사례 src/test/resources/error-cases.json 을
 * 서버는 ErrorValidatorTest, 이 파일은 tools/check-error-rules.sh 가 돌린다.
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md §7
 */
(function (global) {
    'use strict';

    var MODES = ['DISCARD', 'TIMEOUT', 'GARBAGE', 'DISCONNECT', 'SIMULATION', 'STATUS'];
    var SYSTEM_MODES = ['DISCARD', 'TIMEOUT', 'GARBAGE', 'DISCONNECT'];

    /** 모드 칸 — ErrorForm.FIELDS 와 같은 순서 */
    var FIELDS = ['durationSeconds', 'delaySeconds', 'length', 'simulationId', 'simulationName', 'value', 'holdSeconds', 'statusCode'];

    var ALLOWED = {
        DISCARD: ['durationSeconds'],
        DISCONNECT: ['durationSeconds'],
        TIMEOUT: ['durationSeconds', 'delaySeconds'],
        GARBAGE: ['durationSeconds', 'length'],
        SIMULATION: ['simulationId', 'simulationName', 'value', 'holdSeconds'],
        STATUS: ['simulationId', 'simulationName', 'value', 'holdSeconds', 'statusCode']
    };

    /** STATUS 가 걸 수 있는 OPC UA StatusCode — enums/OpcUaStatus 와 같다 */
    var STATUS_CODES = [
        { name: 'Good', code: 0x00000000 },
        { name: 'Uncertain_LastUsableValue', code: 0x40900000 },
        { name: 'Uncertain_NoCommunicationLastUsableValue', code: 0x408F0000 },
        { name: 'Uncertain_SensorNotAccurate', code: 0x40930000 },
        { name: 'Uncertain_EngineeringUnitsExceeded', code: 0x40940000 },
        { name: 'Uncertain_SubstituteValue', code: 0x40910000 },
        { name: 'Bad_SensorFailure', code: 0x808C0000 },
        { name: 'Bad_DeviceFailure', code: 0x808B0000 },
        { name: 'Bad_CommunicationError', code: 0x80050000 },
        { name: 'Bad_NoCommunication', code: 0x80310000 },
        { name: 'Bad_OutOfService', code: 0x808D0000 },
        { name: 'Bad_WaitingForInitialData', code: 0x80320000 },
        { name: 'Bad_ConfigurationError', code: 0x80890000 }
    ];

    /**
     * STATUS 를 걸 수 있는 프로토콜. 노드 품질이 있는 OPC UA 뿐이다.
     * 노드 품질(StatusCode)이 있는 OPC UA 뿐이다. ErrorValidator.supportsStatus 와 같다.
     */
    function supportsStatus(protocol) {
        return protocol === 'OPC_UA';
    }

    function text(v) {
        if (v === null || v === undefined) return null;
        var s = String(v).trim();
        return s === '' ? null : s;
    }

    function num(v) {
        if (v === null || v === undefined) return null;
        if (typeof v === 'number') return v;
        var s = String(v).trim();
        if (s === '') return null;
        // Java Double.parseDouble 과 맞춘다: 수 모양이 아니면 NaN
        return /^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$/.test(s) ? parseFloat(s) : NaN;
    }

    /** REST 본문·엑셀 한 행 → 폼. ErrorForm.fromRow 와 같다 */
    function formFromRow(r) {
        var f = {
            mode: text(r.mode),
            frequency: num(r.frequency),
            interval: num(r.interval),
            enabled: num(r.enabled),
            durationSeconds: num(r.durationSeconds),
            delaySeconds: num(r.delaySeconds),
            length: num(r.length),
            simulationId: num(r.simulationId),
            simulationName: text(r.simulationName),
            value: num(r.value),
            holdSeconds: num(r.holdSeconds),
            statusCode: null,
            statusCodeText: null
        };
        var sc = text(r.statusCode);
        if (sc !== null) {
            var named = STATUS_CODES.filter(function (s) { return s.name === sc; })[0];
            f.statusCode = named ? named.code : num(r.statusCode);
            if (typeof r.statusCode !== 'number') f.statusCodeText = sc;
        }
        return f;
    }

    function isInt(v) {
        return typeof v === 'number' && isFinite(v) && Math.floor(v) === v;
    }

    function intIn(v, min, max) {
        return isInt(v) && v >= min && v <= max;
    }

    function modeOf(raw) {
        if (raw === null || raw === undefined) return null;
        var s = String(raw).trim().toUpperCase();
        return MODES.indexOf(s) >= 0 ? s : null;
    }

    function fmt(v) {
        return String(v);
    }

    function hasValue(f, name) {
        var v = f[name];
        if (name === 'simulationName') return v !== null && v !== undefined && String(v).trim() !== '';
        return v !== null && v !== undefined;
    }

    /**
     * 문제가 없으면 null, 있으면 첫 문제의 문구.
     * ctx = { protocol, simulations: { id: name }, existingMode }
     */
    function validate(f, ctx) {
        var sims = (ctx && ctx.simulations) || {};
        if (f.mode === null || f.mode === undefined || String(f.mode).trim() === '') return 'Missing mode.';
        var mode = modeOf(f.mode);
        if (mode === null) return 'Invalid mode "' + String(f.mode).trim() + '".';
        if (ctx && ctx.existingMode && ctx.existingMode !== mode) return 'The mode of an error cannot be changed.';

        if (!intIn(f.frequency, 0, 100)) return 'Frequency must be 0 to 100.';
        if (!intIn(f.interval, 1, 2147483647)) return 'Interval must be 1 second or more.';
        if (f.enabled !== null && f.enabled !== undefined && !intIn(f.enabled, 0, 1)) return 'Enabled must be 0 or 1.';

        for (var i = 0; i < FIELDS.length; i++) {
            if (hasValue(f, FIELDS[i]) && ALLOWED[mode].indexOf(FIELDS[i]) < 0) {
                return 'Field "' + FIELDS[i] + '" does not apply to ' + mode + ' errors.';
            }
        }

        if (SYSTEM_MODES.indexOf(mode) >= 0) {
            if (!intIn(f.durationSeconds, 1, 300)) return 'Duration must be 1 to 300 seconds.';
            if (mode === 'TIMEOUT' && !intIn(f.delaySeconds, 0, 10)) return 'Delay must be 0 to 10 seconds.';
            if (mode === 'GARBAGE' && !intIn(f.length, 1, 1024)) return 'Length must be 1 to 1024 bytes.';
            if (ctx && ctx.protocol === 'DB') return 'DB devices support SIMULATION errors only.';
            return null;
        }

        var names = Object.keys(sims).map(function (k) { return sims[k]; });
        if (f.simulationId !== null && f.simulationId !== undefined) {
            if (!isInt(f.simulationId) || !Object.prototype.hasOwnProperty.call(sims, String(f.simulationId))) {
                return 'Simulation ' + fmt(f.simulationId) + ' does not belong to this device.';
            }
        } else if (hasValue(f, 'simulationName')) {
            if (names.indexOf(String(f.simulationName).trim()) < 0) {
                return 'Simulation "' + String(f.simulationName).trim() + '" does not exist on this device.';
            }
        } else {
            return 'Choose a simulation for the error.';
        }

        var badNumber = function (v) { return typeof v !== 'number' || !isFinite(v); };
        if (mode === 'SIMULATION') {
            if (f.value === null || f.value === undefined || badNumber(f.value)) return 'Error value must be a number.';
            if (f.holdSeconds !== null && f.holdSeconds !== undefined && !intIn(f.holdSeconds, 0, 60)) return 'Hold must be 0 to 60 seconds.';
            if (ctx && ctx.protocol === 'DB' && f.holdSeconds !== null && f.holdSeconds !== undefined && f.holdSeconds > 0) {
                return 'DB devices cannot hold a value. Set hold to 0.';
            }
            return null;
        }

        if (f.value !== null && f.value !== undefined && badNumber(f.value)) return 'Error value must be a number.';
        if (!intIn(f.holdSeconds, 1, 60)) return 'Hold must be 1 to 60 seconds.';
        if (f.statusCode === null || f.statusCode === undefined) return 'Choose a status code.';
        if (!isInt(f.statusCode) || !STATUS_CODES.some(function (s) { return s.code === f.statusCode; })) {
            if (f.statusCodeText !== null && f.statusCodeText !== undefined) return 'Unknown status code "' + f.statusCodeText + '".';
            return 'Unknown status code ' + fmt(f.statusCode) + '.';
        }
        if (!supportsStatus(ctx && ctx.protocol)) return 'STATUS errors are for OPC UA devices only.';
        return null;
    }

    function statusName(code) {
        var s = STATUS_CODES.filter(function (x) { return x.code === code; })[0];
        return s ? s.name : '0x' + ('00000000' + code.toString(16).toUpperCase()).slice(-8);
    }

    global.CtsErrorRules = {
        MODES: MODES,
        SYSTEM_MODES: SYSTEM_MODES,
        FIELDS: FIELDS,
        ALLOWED: ALLOWED,
        STATUS_CODES: STATUS_CODES,
        supportsStatus: supportsStatus,
        formFromRow: formFromRow,
        validate: validate,
        modeOf: modeOf,
        statusName: statusName
    };
})(window);
