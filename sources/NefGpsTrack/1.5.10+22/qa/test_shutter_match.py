"""快门轨迹与普通路径在导入、预览、写入及合并时的回归测试。"""
import json
import os
import shutil
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "windows"))
import app
import batch
import clp_codec as codec
from library import Library


T = 1_700_000_000_000
KEY = "synthetic-shutter-fixture"


def point(t, **fields):
    return dict(dict(t=t, lat=30., lon=105., hacc=4, speed=None, bearing=None,
                     provider="gps", alt=13., altSource="provided-msl"), **fields)


def mark(**fields):
    fix = point(T + 4000, lat=31., alt=51.)
    return dict(dict(name="DSC_0001", t=T, receivedMs=T + 1000, source="wifi",
                     timeSource="camera", position="fix", lat=31., lon=105.,
                     fixStatus="ok", fix=fix), **fields)


def payload(*shots, **fields):
    return dict(dict(schema=codec.SCHEMA, createdUtcMs=T, shots=list(shots),
                     points=[point(T - 15000), point(T + 15000)]), **fields)


def parsed(*shots, **fields):
    return codec._parse_payload(json.dumps(payload(*shots, **fields)).encode())


def pick(*shots, name="dsc_0001", capture=T, **fields):
    source = batch._track_source(Path("test.clp"), "test", parsed(*shots, **fields))
    result = batch.pick_track([source], capture, name)
    return result[1] if result else None


class ShutterMatchTest(unittest.TestCase):
    def test_bluetooth_identity_and_fallback(self):
        confirmed = mark(source="ble")
        self.assertIn("蓝牙成片", pick(confirmed).timing_note)
        self.assertEqual(pick(confirmed, name="OLD").location_source, "轨迹估算")
        self.assertEqual(pick(confirmed, capture=T+3000).location_source, "轨迹估算")
        self.assertIn("共用", pick(dict(confirmed, fixStatus="shared")).timing_note)
        for invalid in [dict(name=""),dict(receivedMs=T+5001),dict(timeSource="event"),dict(receivedMs=None)]:
            with self.assertRaises(codec.ClpError):
                parsed(dict(confirmed,**invalid))

    def test_old_and_new_flags(self):
        self.assertFalse(parsed().shutter_mode)
        self.assertTrue(parsed(mark()).shutter_mode)
        self.assertTrue(parsed(shutterMode=True).shutter_mode)
        self.assertEqual(pick(shutterMode=True).location_source, "轨迹估算")
        self.assertEqual(pick().location_source, "")
        self.assertEqual(pick(points=[point(T)], mode="single", capture=0).method, "single")
        self.assertIsNone(pick(mark(), name="unrelated", points=[point(T)]))
        self.assertIsNone(pick(mark(), name="unrelated", points=[]))
        self.assertEqual(pick(mark(), points=[]).method, "shutter-fix")

    def test_per_shot_location_takes_priority(self):
        for delta in (-2000, 0, 2000):
            match = pick(mark(t=T + delta))
            self.assertEqual((match.location_source, match.point.lat, match.point.alt),
                             ("快门匹配", 31, 51))
        self.assertEqual(pick(mark(t=T + 2001)).location_source, "轨迹估算")
        self.assertEqual(pick(mark(), name="DSC_0002").point.lat, 30)
        self.assertEqual(pick(mark(), mark(name="DSC_0002")).point.lat, 31)
        self.assertEqual(pick(mark(), mark(t=T + 8000)).point.lat, 31)
        self.assertEqual(pick(mark(), mark(t=T + 1)).location_source, "轨迹估算")
        self.assertIn("共用", pick(mark(fixStatus="shared")).timing_note)

    def test_event_is_not_capture_time(self):
        for delay in (0, 5000):
            event = mark(timeSource="event", t=T + delay, receivedMs=T + delay,
                         fix=point(T + delay + 21000, lat=31))
            self.assertIn("接收", pick(event).timing_note)
        for delay in (-1, 5001):
            event = mark(timeSource="event", t=T + delay, receivedMs=T + delay,
                         fix=point(T + delay + 1, lat=31))
            self.assertEqual(pick(event).location_source, "轨迹估算")
        event = dict(name="DSC_0001", t=T, source="wifi", timeSource="event",
                     position="sample", lat=30., lon=105.)
        self.assertEqual(pick(event, points=[point(T), point(T + 2000)]).location_source, "轨迹估算")

    def test_rejects_bad_observations(self):
        for fields in (dict(t=T + 999), dict(t=T + 22001), dict(hacc=101), dict(hacc=None)):
            fix = dict(mark()["fix"], **fields)
            self.assertEqual(pick(mark(fix=fix)).location_source, "轨迹估算")
        for status in ("timeout", "pending", "failed"):
            self.assertEqual(pick(mark(fixStatus=status)).location_source, "轨迹估算")
        for fix in (point(T + 1000, lat=31, altSource="ellipsoid"),
                    point(T + 1000, lat=31, alt=None, ellipsoidAlt=100)):
            self.assertIsNone(pick(mark(fix=fix)).point.alt)

    def test_validates_new_fields(self):
        for shot in (mark(fix=None), mark(fixStatus="yes"), mark(receivedMs=False),
                     mark(lat=32), mark(fix=point(T, hacc=-1, lat=31))):
            with self.assertRaises(codec.ClpError):
                parsed(shot)
        with self.assertRaises(codec.ClpError):
            parsed(shutterMode=1)

    def test_legacy_mark_requires_track_evidence(self):
        shot = dict(name="DSC_0001", t=T, timeSource="exif", source="snapbridge",
                    position="estimated", lat=30., lon=105.)
        self.assertEqual(pick(shot).method, "shutter-estimated")
        self.assertEqual(pick(dict(shot, lat=32.)).location_source, "轨迹估算")
        same = pick(dict(shot, position="sample"), points=[point(T)])
        self.assertEqual(same.method, "shutter-sample")
        self.assertEqual(pick(shot, points=[point(T - 60000), point(T + 60001)]).method, "curve-long-gap")

    def test_merged_and_separate_use_the_same_evidence(self):
        first = (Path("normal.clp"), "normal", parsed(points=[point(T), point(T + 15000)]))
        second = (Path("shutter.clp"), "shutter", parsed(mark()))
        for tracks in ([first, second], [second, second]):
            for sources in ([batch.merge_sources(tracks)], [batch._track_source(*r) for r in tracks]):
                match = batch.pick_track(sources, T, "DSC_0001")[1]
                self.assertEqual(match.location_source, "快门匹配" if tracks[0] == first else "轨迹估算")
        empty = batch.merge_sources([(Path("a"), "a", parsed(mark(), points=[]))])
        self.assertEqual(batch.pick_track([empty], T, "DSC_0001")[1].point.lat, 31.)
        self.assertIsNone(batch.pick_track([empty], T, "DSC_0002"))


class ShutterFlowTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.lib = Library(root / "tracks")
        self.lib.set_password(KEY)
        self.photo = root / "photos" / "dsc_0001.JPG"
        self.photo.parent.mkdir()
        self.photo.write_bytes(b"synthetic")
        self.track = root / "test.clp"
        self.options = batch.Options((self.track,), None, (self.photo,), root / "output", "+08:00", 3)
        self.exif = Mock()
        self.exif.metadata.return_value = {"File:FileType": "JPEG",
                                            "ExifIFD:DateTimeOriginal": "2023:11:15 06:13:17"}
        self.exif.has_existing_position.return_value = False
        self.exif.has_existing_gps.return_value = False

    def test_import_no_gps_and_refresh_old_summary(self):
        unknown = dict(name="DSC_0001", source="wifi", timeSource="event", t=T - 10,
                       position="unknown", fixStatus="timeout")
        for raw in (payload(unknown, points=[]), payload(shutterMode=True), payload(mark())):
            stem = self.lib.import_bytes("test.clp", codec.encrypt_clp(raw, KEY))
            data = self.lib.load(self.lib.path(stem))
            self.assertEqual(data["shots"], raw["shots"])
            self.assertTrue(data["shutterMode"])
            summary = next(r for r in self.lib.list() if r["id"] == stem)
            self.assertTrue(summary["shutterMode"])
            self.assertEqual(summary["shotCount"], len(raw["shots"]))
            if not raw["points"]:
                self.assertEqual(summary["started"], T - 10)
            del summary["shutterMode"]
            self.assertTrue(next(r for r in self.lib.list() if r["id"] == stem)["shutterMode"])

    def test_add_time_correction_preview_write_and_manual_adjustment(self):
        self.track.write_bytes(codec.encrypt_clp(payload(mark(timeSource="event", t=T + 1000)), KEY))
        other = self.photo.with_name("DSC_0002.JPG")
        other.write_bytes(b"synthetic")
        opts = replace(self.options, files=(self.photo, other))
        plan = batch.prepare_plan(opts, KEY, self.exif)
        self.assertEqual([r.capture_ms for r in plan.rows], [T, T])
        api = app.Api(self.lib, Mock())
        api.plan = plan
        api._publish_plan(plan)
        for stage in ("points", "written"):
            if stage == "written":
                with patch("app.ExifTool", return_value=self.exif):
                    api._write()
            self.assertEqual([p["locationSource"] for p in api.job[stage]], ["快门匹配", "轨迹估算"])
            self.assertEqual([p["lat"] for p in api.job[stage]], [31, 30])
            self.assertIn("接收", api.job["rows"][0][3])
            for row, location in zip(api.job["rows"], ("快门匹配", "轨迹估算")):
                self.assertEqual(len(row), 5)
                self.assertTrue(row[3].startswith(location + " · "))
        self.assertEqual([call.args[1].t for call in self.exif.verify_gps.call_args_list], [T, T])
        revised = batch.manual_plan(plan, [1], 40., 110.)
        self.assertEqual(revised.rows[0].match.location_source, "")
        self.assertEqual(self.photo.read_bytes(), b"synthetic")

    def test_skip_missing_time_and_long_gap(self):
        self.track.write_bytes(codec.encrypt_clp(payload(shutterMode=True,
                                                        points=[point(T - 60000), point(T + 60001)]), KEY))
        plan = batch.prepare_plan(self.options, KEY, self.exif)
        self.assertEqual(plan.rows[0].status, "review")
        self.assertEqual(batch.execute_plan(plan, self.exif)[0].result, "skipped")
        self.track.write_bytes(codec.encrypt_clp(payload(mark()), KEY))
        del self.exif.metadata.return_value["ExifIFD:DateTimeOriginal"]
        plan = batch.prepare_plan(self.options, KEY, self.exif)
        self.assertIsNone(plan.rows[0].match)
        self.assertIn("DateTimeOriginal", plan.rows[0].reason)
        self.exif.write_gps.assert_not_called()

    @unittest.skipUnless(os.environ.get("NEFGPSTRACK_EXIFTOOL"), "requires ExifTool")
    def test_jpeg_and_dng_real_gps_round_trip(self):
        tool = batch.ExifTool()
        qa = Path(__file__).parent / "formats"
        raw = self.photo.with_suffix(".dng")
        other = self.photo.with_name("DSC_0002.JPG")
        files = (self.photo, raw, other)
        for photo in files:
            shutil.copyfile(qa / ("shot" + photo.suffix.lower()), photo)
        tool._run(["-overwrite_original", "-EXIF:DateTimeOriginal=2023:11:15 06:13:17",
                   *map(str, files)])
        original = [photo.read_bytes() for photo in files]
        self.track.write_bytes(codec.encrypt_clp(payload(mark()), KEY))
        opts = replace(self.options, files=files)
        plan = batch.prepare_plan(opts, KEY, tool)
        rows = batch.execute_plan(plan, tool)
        self.assertEqual(len(rows), 3)
        for row in rows:
            self.assertEqual(row.result, "written", row.detail)
            matched = row.plan.source != other
            self.assertIn("快门匹配" if matched else "轨迹估算", row.detail)
            expected = codec.TrackPoint(**(mark()["fix"] if matched else point(T)))
            tool.verify_gps(row.destination, replace(expected, t=T))
        self.assertEqual([photo.read_bytes() for photo in files], original)
