import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT / "windows"))
from clp_codec import _parse_payload, decode_payload, ClpError, encrypt_clp
from library import Library


class CameraTest(unittest.TestCase):
    def test_admits_only_valid_markers(self):
        base={"schema":"nef-gps-track/1","createdUtcMs":1,"points":[]}
        mark=dict(name="DSC_0012",t=2,timeSource="event",source="wifi",position="unknown")
        _parse_payload(json.dumps(base).encode())
        _parse_payload(json.dumps(dict(base,shots=[mark])).encode())
        for invalid in [None, [dict(mark,lat=0)], [dict(mark,t=False)], [dict(mark,position="sample",lat=91,lon=2)]]:
            with self.assertRaises(ClpError):
                _parse_payload(json.dumps(dict(base,shots=invalid)).encode())

    @unittest.skipUnless(os.environ.get("TUJI_TEST_CLP"),"requires Android synthetic export")
    def test_import_android_shots(self):
        data=Path(os.environ["TUJI_TEST_CLP"]).read_bytes()
        secret="tuji-cross-platform-fixture"
        _,raw=decode_payload(data,secret)
        self.assertEqual([m["name"] for m in raw["shots"]],["DSC_0001","DSC_0002"])
        with tempfile.TemporaryDirectory() as tmp:
            lib=Library(tmp)
            lib.set_password(secret)
            key=lib.import_bytes("test.clp",data)
            self.assertEqual(lib.list()[0]["shotCount"],2)
            saved=lib.load(lib.path(key))
            self.assertEqual(saved["shots"],raw["shots"])
            self.assertEqual(saved["rawPoints"],raw["rawPoints"])
            self.assertEqual(decode_payload(encrypt_clp(saved,secret),secret)[1]["shots"],raw["shots"])
