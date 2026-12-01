"""시험용 최소 OPC UA 클라이언트(opc.tcp, 보안 None, Anonymous).

testkit 은 표준 라이브러리만 쓴다. 그래서 OPC UA 바이너리 인코딩(Part 6)을 필요한 만큼만 직접 짠다.
Hello → OpenSecureChannel → CreateSession → ActivateSession → Browse·Read·Write →
CreateSubscription·CreateMonitoredItems·Publish 까지. 설계: docs/OPC_UA_SIMULATION_DESIGN.md §12.3

    with UaClient('opc.tcp://127.0.0.1:4840/cts') as c:
        dv = c.read('ns=2;s=Boiler1.Temperature')   # DataValue(value, vtype, status, source_ts)
        st = c.write('ns=2;s=Boiler1.Temperature', 1.5, 'Double')
        refs = c.browse('i=85')                     # Objects 폴더 아래 [(browse_name, node_id, node_class)]
"""
import os
import socket
import struct
import time
from collections import namedtuple

# 서비스의 DefaultBinary 인코딩 NodeId (ns=0)
OPN_REQ, OPN_RES = 446, 449
CLO_REQ = 452
CREATE_SESSION_REQ, CREATE_SESSION_RES = 461, 464
ACTIVATE_SESSION_REQ, ACTIVATE_SESSION_RES = 467, 470
CLOSE_SESSION_REQ = 473
BROWSE_REQ, BROWSE_RES = 527, 530
READ_REQ, READ_RES = 631, 634
WRITE_REQ, WRITE_RES = 673, 676
CREATE_MI_REQ, CREATE_MI_RES = 751, 754
CREATE_SUB_REQ, CREATE_SUB_RES = 787, 790
PUBLISH_REQ, PUBLISH_RES = 826, 829
SERVICE_FAULT = 397
ANONYMOUS_TOKEN = 321
DATA_CHANGE = 811

SECURITY_NONE = 'http://opcfoundation.org/UA/SecurityPolicy#None'

# Variant 타입 번호
VTYPES = {'Boolean': 1, 'SByte': 2, 'Byte': 3, 'Int16': 4, 'UInt16': 5, 'Int32': 6, 'UInt32': 7,
          'Int64': 8, 'UInt64': 9, 'Float': 10, 'Double': 11, 'String': 12}
VNAMES = {v: k for k, v in VTYPES.items()}
VFMT = {1: '<?', 2: '<b', 3: '<B', 4: '<h', 5: '<H', 6: '<i', 7: '<I', 8: '<q', 9: '<Q', 10: '<f', 11: '<d'}

# 이 시험에 나오는 StatusCode 이름
STATUS = {
    0: 'Good', 0x00A50000: 'Good_NoData',
    0x80340000: 'Bad_NodeIdUnknown', 0x803B0000: 'Bad_NotWritable', 0x80740000: 'Bad_TypeMismatch',
    0x803C0000: 'Bad_OutOfRange', 0x80890000: 'Bad_ConfigurationError', 0x80310000: 'Bad_NoCommunication',
    0x80050000: 'Bad_CommunicationError', 0x801F0000: 'Bad_UserAccessDenied', 0x800A0000: 'Bad_Timeout',
    0x80560000: 'Bad_TooManySessions', 0x808C0000: 'Bad_SensorFailure', 0x40900000: 'Uncertain_LastUsableValue',
    0x80550000: 'Bad_SecurityPolicyRejected', 0x80200000: 'Bad_IdentityTokenInvalid', 0x80210000: 'Bad_IdentityTokenRejected',
}

DataValue = namedtuple('DataValue', 'value vtype status source_ts')


class UaError(Exception):
    def __init__(self, status, message=''):
        super().__init__('%s %s' % (status_name(status), message))
        self.status = status


def status_name(code):
    return STATUS.get(code, '0x%08X' % code)


# ── 인코딩 ─────────────────────────────────────────────────────────────

def _u8(v): return struct.pack('<B', v)
def _u16(v): return struct.pack('<H', v)
def _u32(v): return struct.pack('<I', v)
def _i32(v): return struct.pack('<i', v)
def _i64(v): return struct.pack('<q', v)
def _f64(v): return struct.pack('<d', v)


def _string(s):
    if s is None:
        return _i32(-1)
    b = s.encode('utf-8')
    return _i32(len(b)) + b


def _bytestring(b):
    return _i32(-1) if b is None else _i32(len(b)) + b


def _now():
    # 1601-01-01 부터 100ns 단위
    return int((time.time() + 11644473600) * 10_000_000)


def parse_node_id(text):
    """'ns=2;s=A' / 's=A' / 'i=85' / 'ns=2;i=7' → (ns, kind, id)."""
    ns = 0
    t = text.strip()
    if t.startswith('ns='):
        semi = t.index(';')
        ns = int(t[3:semi])
        t = t[semi + 1:]
    elif not t.startswith('i='):
        ns = 2                                   # CTS 노드는 ns=2(s= 만 쓰면 2)
    kind, ident = t[0], t[2:]
    return ns, kind, (int(ident) if kind == 'i' else ident)


def node_id(text_or_tuple):
    ns, kind, ident = parse_node_id(text_or_tuple) if isinstance(text_or_tuple, str) else text_or_tuple
    if kind == 'i':
        if ns == 0 and ident < 256:
            return _u8(0) + _u8(ident)
        if ns < 256 and ident < 65536:
            return _u8(1) + _u8(ns) + _u16(ident)
        return _u8(2) + _u16(ns) + _u32(ident)
    if kind == 'g':
        return _u8(4) + _u16(ns) + ident
    if kind == 'b':
        return _u8(5) + _u16(ns) + _bytestring(ident)
    return _u8(3) + _u16(ns) + _string(ident)


NULL_NODE = b'\x00\x00'


def _null_ext():
    return NULL_NODE + _u8(0)


def _request_header(token, handle, timeout_ms=5000):
    return (token + _i64(_now()) + _u32(handle) + _u32(0) + _string(None) + _u32(timeout_ms) + _null_ext())


def _variant(value, vtype):
    t = VTYPES[vtype]
    if t == 12:
        return _u8(t) + _string(value)
    return _u8(t) + struct.pack(VFMT[t], value)


# ── 디코딩 ─────────────────────────────────────────────────────────────

class Reader:
    def __init__(self, data):
        self.b = data
        self.p = 0

    def take(self, n):
        v = self.b[self.p:self.p + n]
        self.p += n
        return v

    def fmt(self, f):
        n = struct.calcsize(f)
        return struct.unpack(f, self.take(n))[0]

    def u8(self): return self.fmt('<B')
    def u16(self): return self.fmt('<H')
    def u32(self): return self.fmt('<I')
    def i32(self): return self.fmt('<i')
    def i64(self): return self.fmt('<q')
    def f64(self): return self.fmt('<d')
    def boolean(self): return self.u8() != 0

    def string(self):
        n = self.i32()
        return None if n < 0 else self.take(n).decode('utf-8')

    def bytestring(self):
        n = self.i32()
        return None if n < 0 else self.take(n)

    def node_id(self):
        enc = self.u8()
        base = enc & 0x3F
        if base == 0:
            nid = (0, 'i', self.u8())
        elif base == 1:
            ns = self.u8()
            nid = (ns, 'i', self.u16())
        elif base == 2:
            ns = self.u16()
            nid = (ns, 'i', self.u32())
        elif base == 3:
            ns = self.u16()
            nid = (ns, 's', self.string())
        elif base == 4:
            ns = self.u16()
            nid = (ns, 'g', self.take(16))
        else:
            ns = self.u16()
            nid = (ns, 'b', self.bytestring())
        if enc & 0x80:
            self.string()                         # NamespaceUri
        if enc & 0x40:
            self.u32()                            # ServerIndex
        return nid

    def qualified_name(self):
        ns = self.u16()
        return ns, self.string()

    def localized_text(self):
        mask = self.u8()
        locale = self.string() if mask & 1 else None
        text = self.string() if mask & 2 else None
        return text if text is not None else locale

    def diagnostic(self):
        mask = self.u8()
        if mask & 0x01: self.i32()
        if mask & 0x02: self.i32()
        if mask & 0x04: self.i32()
        if mask & 0x08: self.i32()
        if mask & 0x10: self.string()
        if mask & 0x20: self.u32()
        if mask & 0x40: self.diagnostic()

    def extension_object(self):
        type_id = self.node_id()
        enc = self.u8()
        body = self.bytestring() if enc in (1, 2) else None
        return type_id, body

    def variant(self):
        mask = self.u8()
        t = mask & 0x3F
        if mask & 0x80:
            n = self.i32()
            vals = [self._scalar(t) for _ in range(max(0, n))]
            if mask & 0x40:
                for _ in range(self.i32()):
                    self.i32()
            return vals, VNAMES.get(t, t)
        return self._scalar(t), VNAMES.get(t, t)

    def _scalar(self, t):
        if t == 0:
            return None
        if t in VFMT:
            return self.fmt(VFMT[t])
        if t == 12:
            return self.string()
        if t == 13:
            return self.i64()
        if t == 15:
            return self.bytestring()
        if t == 17:
            return self.node_id()
        if t == 19:
            return self.u32()
        if t == 20:
            return self.qualified_name()
        if t == 21:
            return self.localized_text()
        if t == 22:
            return self.extension_object()
        raise ValueError('variant type %d not supported' % t)

    def data_value(self):
        mask = self.u8()
        value, vtype = (self.variant() if mask & 0x01 else (None, None))
        status = self.u32() if mask & 0x02 else 0
        source = self.i64() if mask & 0x04 else None
        if mask & 0x08: self.i64()
        if mask & 0x10: self.u16()
        if mask & 0x20: self.u16()
        return DataValue(value, vtype, status, source)

    def response_header(self):
        self.i64()                                # Timestamp
        self.u32()                                # RequestHandle
        result = self.u32()
        self.diagnostic()
        n = self.i32()
        for _ in range(max(0, n)):
            self.string()
        self.extension_object()
        return result

    def array(self, item):
        n = self.i32()
        return [item() for _ in range(max(0, n))]


def ts_to_epoch(ts):
    return None if not ts else ts / 10_000_000 - 11644473600


# ── 클라이언트 ─────────────────────────────────────────────────────────

class UaClient:
    def __init__(self, url, timeout=5.0):
        self.url = url
        rest = url[len('opc.tcp://'):]
        hostport = rest.split('/', 1)[0]
        host, port = hostport.rsplit(':', 1)
        self.sock = socket.create_connection((host, int(port)), timeout=timeout)
        self.sock.settimeout(timeout)
        self.channel_id = 0
        self.token_id = 0
        self.seq = 1
        self.req_id = 1
        self.handle = 1
        self.auth = NULL_NODE
        self._hello()
        self._open()
        self._create_session()
        self._activate()

    # 연결 ─────────────────────────────────────────

    def _send(self, kind, body):
        self.sock.sendall(kind + b'F' + _u32(8 + len(body)) + body)

    def _recv(self):
        """(type, body) 하나. 중간 조각(C)이면 이어 붙인다."""
        whole = b''
        while True:
            head = self._read(8)
            kind, chunk = head[:3], head[3:4]
            size = struct.unpack('<I', head[4:8])[0]
            body = self._read(size - 8)
            if kind == b'ERR':
                r = Reader(body)
                code = r.u32()
                raise UaError(code, r.string() or '')
            if kind in (b'MSG', b'OPN', b'CLO'):
                r = Reader(body)
                r.u32()                                       # SecureChannelId
                if kind == b'OPN':
                    r.string(); r.bytestring(); r.bytestring()
                else:
                    r.u32()                                   # TokenId
                r.u32(); r.u32()                              # Sequence, RequestId
                body = body[r.p:]
            whole += body
            if chunk == b'F':
                return kind, whole
            if chunk == b'A':
                raise UaError(0x80000000, 'aborted chunk')

    def _read(self, n):
        buf = b''
        while len(buf) < n:
            part = self.sock.recv(n - len(buf))
            if not part:
                raise ConnectionError('connection closed')
            buf += part
        return buf

    def _hello(self):
        self._send(b'HEL', _u32(0) + _u32(65536) + _u32(65536) + _u32(0) + _u32(0) + _string(self.url))
        kind, _ = self._recv()
        if kind != b'ACK':
            raise UaError(0x80000000, 'expected ACK, got %s' % kind)

    def _open(self):
        body = (_u32(0) + _string(SECURITY_NONE) + _bytestring(None) + _bytestring(None)
                + _u32(self._next_seq()) + _u32(self._next_req())
                + node_id((0, 'i', OPN_REQ)) + _request_header(NULL_NODE, self._next_handle())
                + _u32(0) + _u32(0) + _u32(1) + _bytestring(b'') + _u32(600000))
        self._send(b'OPN', body)
        kind, data = self._recv()
        r = Reader(data)
        r.node_id()
        result = r.response_header()
        if result:
            raise UaError(result, 'OpenSecureChannel')
        r.u32()                                       # ServerProtocolVersion
        self.channel_id = r.u32()
        self.token_id = r.u32()

    def _next_seq(self):
        self.seq += 1
        return self.seq - 1

    def _next_req(self):
        self.req_id += 1
        return self.req_id - 1

    def _next_handle(self):
        self.handle += 1
        return self.handle - 1

    def call(self, type_id, body, expect, timeout_ms=5000):
        """서비스 하나. 응답 본문의 Reader 를 응답 헤더 뒤에 둔 채 돌려준다."""
        msg = (_u32(self.channel_id) + _u32(self.token_id) + _u32(self._next_seq()) + _u32(self._next_req())
               + node_id((0, 'i', type_id)) + _request_header(self.auth, self._next_handle(), timeout_ms) + body)
        self._send(b'MSG', msg)
        _, data = self._recv()
        r = Reader(data)
        nid = r.node_id()
        result = r.response_header()
        if nid[2] == SERVICE_FAULT or result & 0x80000000:
            raise UaError(result, 'service %d' % type_id)
        if nid[2] != expect:
            raise UaError(0x80000000, 'unexpected response %s' % (nid,))
        return r

    def _create_session(self):
        client = (_string('urn:onionsoftware:cts:testkit') + _string('urn:onionsoftware:cts:testkit')
                  + _u8(2) + _string('testkit') + _i32(1) + _string(None) + _string(None) + _i32(-1))
        body = (client + _string(None) + _string(self.url) + _string('testkit') + _bytestring(os.urandom(32))
                + _bytestring(None) + _f64(60000) + _u32(0))
        r = self.call(CREATE_SESSION_REQ, body, CREATE_SESSION_RES)
        r.node_id()                                   # SessionId
        self.auth = node_id(r.node_id())             # AuthenticationToken

    def _activate(self):
        token_body = _string('anonymous')
        token = node_id((0, 'i', ANONYMOUS_TOKEN)) + _u8(1) + _bytestring(token_body)
        body = (_string(None) + _bytestring(None) + _i32(0) + _i32(0) + token + _string(None) + _bytestring(None))
        self.call(ACTIVATE_SESSION_REQ, body, ACTIVATE_SESSION_RES)

    def close(self):
        try:
            self.call(CLOSE_SESSION_REQ, _u8(1), CLOSE_SESSION_REQ + 3)
        except Exception:
            pass
        try:
            msg = (_u32(self.channel_id) + _u32(self.token_id) + _u32(self._next_seq()) + _u32(self._next_req())
                   + node_id((0, 'i', CLO_REQ)) + _request_header(self.auth, self._next_handle()))
            self._send(b'CLO', msg)
        except Exception:
            pass
        self.sock.close()

    def __enter__(self):
        return self

    def __exit__(self, *a):
        self.close()

    # 서비스 ───────────────────────────────────────

    def read(self, node, attribute=13):
        return self.read_many([node], attribute)[0]

    def read_many(self, nodes, attribute=13):
        items = b''.join(node_id(n) + _u32(attribute) + _string(None) + _u16(0) + _string(None) for n in nodes)
        r = self.call(READ_REQ, _f64(0) + _i32(2) + _i32(len(nodes)) + items, READ_RES)
        return r.array(r.data_value)

    def write(self, node, value, vtype):
        """노드 하나에 Value 를 쓰고 그 StatusCode 를 돌려준다."""
        item = node_id(node) + _u32(13) + _string(None) + _u8(0x01) + _variant(value, vtype)
        r = self.call(WRITE_REQ, _i32(1) + item, WRITE_RES)
        return r.array(r.u32)[0]

    def browse(self, node):
        """[(browse_name, node_id 튜플, node_class)]"""
        desc = node_id(node) + _i32(0) + node_id((0, 'i', 33)) + _u8(1) + _u32(0) + _u32(63)
        view = NULL_NODE + _i64(0) + _u32(0)
        r = self.call(BROWSE_REQ, view + _u32(0) + _i32(1) + desc, BROWSE_RES)
        n = r.i32()
        out = []
        for _ in range(n):
            status = r.u32()
            r.bytestring()
            for _ in range(max(0, r.i32())):
                r.node_id()                           # ReferenceType
                r.boolean()
                target = r.node_id()
                _, name = r.qualified_name()
                r.localized_text()
                node_class = r.i32()
                r.node_id()                           # TypeDefinition
                out.append((name, target, node_class))
            if status:
                raise UaError(status, 'browse')
        return out

    def subscribe(self, nodes, publishing_ms=100, sampling_ms=50):
        """구독 하나에 노드들을 걸고 subscription id 를 돌려준다. 값은 publish() 로 받는다."""
        body = _f64(publishing_ms) + _u32(600) + _u32(10) + _u32(0) + _u8(1) + _u8(0)
        r = self.call(CREATE_SUB_REQ, body, CREATE_SUB_RES)
        sub = r.u32()
        items = b''
        for i, n in enumerate(nodes):
            items += (node_id(n) + _u32(13) + _string(None) + _u16(0) + _string(None) + _i32(2)
                      + _u32(i + 1) + _f64(sampling_ms) + _null_ext() + _u32(10) + _u8(1))
        r = self.call(CREATE_MI_REQ, _u32(sub) + _i32(2) + _i32(len(nodes)) + items, CREATE_MI_RES)
        n = r.i32()
        for _ in range(n):
            status = r.u32()
            r.u32(); r.f64(); r.u32(); r.extension_object()
            if status:
                raise UaError(status, 'create monitored item')
        self._acks = []
        return sub

    def publish(self, timeout_ms=5000):
        """Publish 한 번. [(client_handle, DataValue)]. keep-alive 면 빈 목록."""
        acks = getattr(self, '_acks', [])
        body = _i32(len(acks)) + b''.join(_u32(s) + _u32(q) for s, q in acks)
        r = self.call(PUBLISH_REQ, body, PUBLISH_RES, timeout_ms)
        sub = r.u32()
        r.array(r.u32)                                # AvailableSequenceNumbers
        r.boolean()                                   # MoreNotifications
        seq = r.u32()
        r.i64()
        out = []
        for _ in range(max(0, r.i32())):
            type_id, data = r.extension_object()
            if type_id[2] != DATA_CHANGE or data is None:
                continue
            d = Reader(data)
            for _ in range(max(0, d.i32())):
                handle = d.u32()
                out.append((handle, d.data_value()))
        self._acks = [(sub, seq)] if out else []
        return out
