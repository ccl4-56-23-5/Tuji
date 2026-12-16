"""Local user-bound DPAPI vault. No secret is returned to the WebView."""
import ctypes as ct
import json
import os
import uuid
from ctypes import wintypes as wt
from pathlib import Path


class Blob(ct.Structure):
    _fields_ = [('size', wt.DWORD), ('data', ct.c_void_p)]


def protect(data, decrypt=False):
    buf = ct.create_string_buffer(data)
    src = Blob(len(data), ct.addressof(buf))
    dest = Blob()
    fn = ct.windll.crypt32.CryptUnprotectData if decrypt else ct.windll.crypt32.CryptProtectData
    if not fn(ct.byref(src), None, None, None, None, 1, ct.byref(dest)):
        raise ct.WinError()
    try:
        return ct.string_at(dest.data, dest.size)
    finally:
        ct.windll.kernel32.LocalFree(ct.c_void_p(dest.data))


def save(path: Path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix('.'+uuid.uuid4().hex+'.tmp')
    try:
        tmp.write_bytes(protect(json.dumps(value, ensure_ascii=False).encode()))
        os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def load(path, default):
    if not path.is_file():
        return default
    return json.loads(protect(path.read_bytes(), True))
