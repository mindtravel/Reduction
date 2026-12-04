"""Local CFAPI fixture with one tiny source and one 17-GiB metadata-only file."""
import contextlib
import ctypes as ct
from ctypes import wintypes as wt
import time
import uuid


DWORD, INT64, PTR, WSTR = wt.DWORD, ct.c_int64, ct.c_void_p, wt.LPCWSTR
GUID = ct.c_ubyte * 16
api = ct.WinDLL("cldapi")


class Registration(ct.Structure):
    _fields_ = [("size", DWORD), ("name", WSTR), ("version", WSTR), ("identity", PTR), ("identitySize", DWORD),
                ("file", PTR), ("fileSize", DWORD), ("provider", GUID)]


class Policies(ct.Structure):
    _fields_ = [(name, DWORD) for name in ("size", "hydration", "population", "inSync", "hardLink", "management")]


class BasicInfo(ct.Structure):
    _fields_ = [(name, INT64) for name in ("created", "accessed", "written", "changed")] + [("attributes", DWORD)]


class Metadata(ct.Structure):
    _fields_ = [("basic", BasicInfo), ("size", INT64)]


class Placeholder(ct.Structure):
    _fields_ = [("name", WSTR), ("metadata", Metadata), ("identity", PTR), ("identitySize", DWORD),
                ("flags", DWORD), ("result", ct.c_int32), ("usn", INT64)]


class CallbackInfo(ct.Structure):
    _fields_ = [("size", DWORD), ("connection", INT64), ("context", PTR), ("volumeGuid", WSTR), ("volumeDos", WSTR),
                ("serial", DWORD), ("rootId", INT64), ("rootIdentity", PTR), ("rootIdentitySize", DWORD),
                ("fileId", INT64), ("fileSize", INT64), ("identity", PTR), ("identitySize", DWORD),
                ("normalized", WSTR), ("transfer", INT64), ("priority", ct.c_ubyte), ("correlation", PTR),
                ("process", PTR), ("request", INT64)]


class Fetch(ct.Structure):
    _fields_ = [("size", DWORD), ("padding", DWORD), ("flags", DWORD), ("offset", INT64), ("length", INT64)]


class OperationInfo(ct.Structure):
    _fields_ = [("size", DWORD), ("kind", DWORD), ("connection", INT64), ("transfer", INT64),
                ("correlation", PTR), ("status", PTR), ("request", INT64)]


class Transfer(ct.Structure):
    _fields_ = [("size", DWORD), ("padding", DWORD), ("flags", DWORD), ("status", ct.c_int32),
                ("buffer", PTR), ("offset", INT64), ("length", INT64)]


Callback = ct.WINFUNCTYPE(None, ct.POINTER(CallbackInfo), ct.POINTER(Fetch))


class Entry(ct.Structure):
    _fields_ = [("kind", DWORD), ("handler", Callback)]


def signature(name, *types):
    fn = getattr(api, name)
    fn.argtypes = list(types)
    fn.restype = ct.c_int32
    return fn


register = signature("CfRegisterSyncRoot", WSTR, ct.POINTER(Registration), ct.POINTER(Policies), DWORD)
unregister = signature("CfUnregisterSyncRoot", WSTR)
connect = signature("CfConnectSyncRoot", WSTR, ct.POINTER(Entry), PTR, DWORD, ct.POINTER(INT64))
disconnect = signature("CfDisconnectSyncRoot", INT64)
create = signature("CfCreatePlaceholders", WSTR, ct.POINTER(Placeholder), DWORD, DWORD, ct.POINTER(DWORD))
execute = signature("CfExecute", ct.POINTER(OperationInfo), ct.POINTER(Transfer))


def checked(operation, hr):
    if hr < 0:
        raise OSError(f"{operation} failed with HRESULT 0x{hr & 0xffffffff:08x}")


@contextlib.contextmanager
def projected_files(root):
    reg = Registration(size=ct.sizeof(Registration), name="Reduction test fixture", version="1",
                       provider=GUID.from_buffer_copy(uuid.uuid4().bytes_le))
    policy = Policies(size=ct.sizeof(Policies), hydration=2, population=3)
    fetched = []
    failures = []

    @Callback
    def fetch(info_ptr, params_ptr):
        info, params = info_ptr.contents, params_ptr.contents
        key = ct.string_at(info.identity, info.identitySize)
        fetched.append((key.decode(), params.offset, params.length))
        payload = b"input"
        expected = key == b"small" and 0 <= params.offset < len(payload) and params.length == len(payload) - params.offset
        data = ct.create_string_buffer(payload[params.offset:]) if expected else None
        op = OperationInfo(ct.sizeof(OperationInfo), 0, info.connection, info.transfer, info.correlation, None, info.request)
        transfer = Transfer(size=ct.sizeof(Transfer), status=0 if expected else -1073741823,
                            buffer=ct.cast(data, PTR), offset=params.offset, length=params.length)
        hr = execute(ct.byref(op), ct.byref(transfer))
        if hr < 0 or not expected:
            failures.append((key, hr))
            print("CFAPI fetch failure", fetched[-1], hex(hr & 0xffffffff), flush=True)

    callbacks = (Entry * 2)(Entry(0, fetch), Entry(0xffffffff, Callback()))
    registered = str(root)
    checked("CfRegisterSyncRoot", register(registered, ct.byref(reg), ct.byref(policy), 0))
    try:
        key = INT64()
        checked("CfConnectSyncRoot", connect(registered, callbacks, None, 0, ct.byref(key)))
        try:
            now = int(time.time() * 10000000) + 116444736000000000
            basic = BasicInfo(now, now, now, now, 0x20)
            ids = [ct.create_string_buffer(b"small"), ct.create_string_buffer(b"large")]
            files = (Placeholder * 2)(
                Placeholder("input.txt", Metadata(basic, 5), ct.cast(ids[0], PTR), 5, 2),
                Placeholder("unopened.bin", Metadata(basic, 17 << 30), ct.cast(ids[1], PTR), 5, 2))
            processed = DWORD()
            checked("CfCreatePlaceholders", create(registered, files, 2, 1, ct.byref(processed)))
            assert processed.value == 2 and all(file.result == 0 for file in files)
            yield fetched
            assert not failures, failures
        finally:
            checked("CfDisconnectSyncRoot", disconnect(key))
    finally:
        checked("CfUnregisterSyncRoot", unregister(registered))
