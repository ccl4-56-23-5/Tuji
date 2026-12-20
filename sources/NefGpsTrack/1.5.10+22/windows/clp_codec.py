"""CLP1 encrypted track interchange format shared with the Android recorder."""

from __future__ import annotations

import json
import math
import os
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC


FIXED_KEY = "tuji-synthetic-test-only"  # QA vectors only, never a runtime default
MAGIC = b"CLP1"
ITERATIONS = 310_000
HEADER_SIZE = 36
MIN_SIZE = HEADER_SIZE + 16
SCHEMA = "nef-gps-track/1"
MAX_FILE_BYTES = 128 * 1024 * 1024
POINT_KEYS = {"t", "lat", "lon", "alt", "hacc", "speed", "bearing", "provider"}


class ClpError(ValueError):
    """The file cannot be authenticated or does not follow CLP1."""


@dataclass(frozen=True)
class TrackPoint:
    t: int
    lat: float
    lon: float
    alt: float | None
    hacc: float | None
    speed: float | None
    bearing: float | None
    provider: str | None
    ellipsoidAlt: float | None = None
    verticalAccuracy: float | None = None
    altAccuracy: float | None = None
    altSource: str | None = None
    altProvider: str | None = None
    altHacc: float | None = None
    altLat: float | None = None
    altLon: float | None = None
    altSourceBeforeMs: int | None = None
    altSourceAfterMs: int | None = None


@dataclass(frozen=True)
class Shot:
    name: str
    t: int
    time_source: str
    position: str
    lat: float | None
    lon: float | None
    received_ms: int | None
    fix_status: str | None
    fix: TrackPoint | None
    source: str = "wifi"


@dataclass(frozen=True)
class Track:
    created_utc_ms: int
    points: tuple[TrackPoint, ...]
    mode: str = "track"
    shutter_mode: bool = False
    shots: tuple[Shot, ...] = ()


def _key(password: str, salt: bytes, iterations: int = ITERATIONS) -> bytes:
    if not isinstance(password, str) or not password:
        raise ClpError("请输入 CLP 密码。")
    return PBKDF2HMAC(
        algorithm=hashes.SHA256(), length=32, salt=salt, iterations=iterations
    ).derive(password.encode("utf-8"))


def _pairs_no_duplicates(items: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in items:
        if key in result:
            raise ClpError(f"JSON 字段重复：{key}")
        result[key] = value
    return result


def _reject_constant(value: str) -> None:
    raise ClpError(f"JSON 包含非法数值：{value}")


def _int64(value: Any, name: str) -> int:
    if type(value) is not int or not -(1 << 63) <= value < (1 << 63):
        raise ClpError(f"{name} 必须是有符号 64 位整数。")
    return value


def _number(value: Any, name: str, *, nullable: bool = False) -> float | None:
    if value is None and nullable:
        return None
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ClpError(f"{name} 必须是有限数值。")
    return float(value)


def _parse_payload(plain: bytes) -> Track:
    try:
        payload = json.loads(
            plain.decode("utf-8", errors="strict"),
            object_pairs_hook=_pairs_no_duplicates,
            parse_constant=_reject_constant,
        )
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ClpError("CLP 明文不是有效 UTF-8 JSON。") from exc
    if not isinstance(payload, dict) or payload.get("schema") != SCHEMA:
        raise ClpError("CLP schema 不受支持。")
    created = _int64(payload.get("createdUtcMs"), "createdUtcMs")
    raw_points = payload.get("points")
    if not isinstance(raw_points, list):
        raise ClpError("points 必须是数组。")

    def parse_point(raw, index) -> TrackPoint:
        if not isinstance(raw, dict) or not POINT_KEYS.issubset(raw):
            raise ClpError(f"第 {index + 1} 个轨迹点缺少必填字段。")
        t = _int64(raw["t"], "t")
        lat = _number(raw["lat"], "lat")
        lon = _number(raw["lon"], "lon")
        alt = _number(raw["alt"], "alt", nullable=True)
        hacc = _number(raw["hacc"], "hacc", nullable=True)
        speed = _number(raw["speed"], "speed", nullable=True)
        bearing = _number(raw["bearing"], "bearing", nullable=True)
        if not -90 <= lat <= 90 or not -180 <= lon <= 180:
            raise ClpError(f"第 {index + 1} 个轨迹点经纬度越界。")
        if hacc is not None and hacc < 0:
            raise ClpError("hacc 不能为负数。")
        if speed is not None and speed < 0:
            raise ClpError("speed 不能为负数。")
        if bearing is not None and not 0 <= bearing < 360:
            raise ClpError("bearing 必须位于 [0,360)。")
        provider = raw["provider"]
        if provider is not None and not isinstance(provider, str):
            raise ClpError("provider 必须是字符串或 null。")
        extra = {}
        if 'altOriginal' in raw:
            _number(raw['altOriginal'], 'altOriginal', nullable=True)
        for name in ('ellipsoidAlt', 'verticalAccuracy', 'altAccuracy', 'altHacc', 'altLat', 'altLon'):
            extra[name] = _number(raw.get(name), name, nullable=True)
        for name in ('verticalAccuracy', 'altAccuracy', 'altHacc'):
            if extra[name] is not None and extra[name] < 0:
                raise ClpError(f'{name} 不能为负数。')
        if extra['altLat'] is not None and not -90 <= extra['altLat'] <= 90:
            raise ClpError('altLat 越界。')
        if extra['altLon'] is not None and not -180 <= extra['altLon'] <= 180:
            raise ClpError('altLon 越界。')
        for name in ('altSource', 'altProvider'):
            extra[name] = raw.get(name)
            if extra[name] is not None and not isinstance(extra[name], str):
                raise ClpError(f'{name} 必须是字符串或 null。')
        for name in ('altSourceBeforeMs', 'altSourceAfterMs'):
            extra[name] = _int64(raw[name], name) if raw.get(name) is not None else None
        return TrackPoint(t, lat, lon, alt, hacc, speed, bearing, provider, **extra)

    points: list[TrackPoint] = []
    for index, raw in enumerate(raw_points):
        point = parse_point(raw, index)
        if points and point.t < points[-1].t:
            raise ClpError("轨迹点必须按 t 升序排列。")
        points.append(point)
    shots = payload.get("shots", [])
    if not isinstance(shots, list):
        raise ClpError("快门标记必须为数组。")
    shutter_mode = payload.get("shutterMode", bool(shots))
    if type(shutter_mode) is not bool:
        raise ClpError("shutterMode必须为布尔值。")
    marks: list[Shot] = []
    for index, shot in enumerate(shots):
        if not isinstance(shot, dict) or not isinstance(shot.get("name"), str) or len(shot["name"]) > 128:
            raise ClpError("快门标记无效。")
        _int64(shot.get("t"), "shots.t")
        received = shot.get("receivedMs")
        if received is not None:
            _int64(received, "shots.receivedMs")
        status = shot.get("fixStatus")
        if status not in (None, "pending", "failed", "timeout", "ok", "shared"):
            raise ClpError("快门定位状态无效。")
        if shot.get("position") not in ("sample", "estimated", "unknown", "fix"):
            raise ClpError("快门位置类型无效。")
        if shot.get("source") not in ("wifi", "ble", "snapbridge") or shot.get("timeSource") not in ("event", "camera", "exif"):
            raise ClpError("快门来源无效。")
        if shot["source"] == "ble" and (
            not shot["name"].strip() or shot["timeSource"] != "camera"
            or received is None or not 0 <= received - shot["t"] <= 5000
        ):
            raise ClpError("蓝牙快门缺少有效成片信息。")
        if shot["position"] != "unknown":
            if abs(_number(shot.get("lat"), "shots.lat")) > 90 or abs(_number(shot.get("lon"), "shots.lon")) > 180:
                raise ClpError("快门位置越界。")
        elif shot.get("lat") is not None or shot.get("lon") is not None:
            raise ClpError("未知位置不能带有坐标。")
        fix = None
        if shot["position"] == "fix":
            fix = parse_point(shot.get("fix"), index)
            if (fix.lat, fix.lon) != (shot["lat"], shot["lon"]):
                raise ClpError("快门坐标与实测定位不符。")
        elif shot.get("fix") is not None:
            raise ClpError("非实测快门不能带有实测定位。")
        marks.append(Shot(shot["name"], shot["t"], shot["timeSource"], shot["position"],
                          shot.get("lat"), shot.get("lon"), received, status, fix, shot["source"]))
    mode = payload.get("mode", "track")
    if mode not in ("track", "single") or (mode == "single" and len(points) != 1):
        raise ClpError("单点补录须恰好包含一个定位点。")
    return Track(created, tuple(points), mode, shutter_mode, tuple(marks))


def decode_payload(blob: bytes, password):
    if not isinstance(blob, bytes) or len(blob) < MIN_SIZE:
        raise ClpError("CLP 文件过短。")
    if len(blob) > MAX_FILE_BYTES:
        raise ClpError("CLP 文件超过 128 MiB 上限。")
    if blob[:4] != MAGIC:
        raise ClpError("CLP 文件标识不正确。")
    iterations = struct.unpack_from(">I", blob, 4)[0]
    if iterations != ITERATIONS:
        raise ClpError("CLP 迭代次数不受支持。")
    header = blob[:HEADER_SIZE]
    salt, nonce = header[8:24], header[24:36]
    passwords = (password,) if isinstance(password, str) else password
    if not passwords:
        raise ClpError("请先在路径库设置与手机一致的CLP口令")
    for secret in passwords:
        try:
            plain = AESGCM(_key(secret, salt, iterations)).decrypt(nonce, blob[HEADER_SIZE:], header)
        except InvalidTag:
            continue
        track = _parse_payload(plain)
        return track, json.loads(plain)
    raise ClpError("口令不匹配或文件损坏，可在路径库添加旧口令")


def decrypt_clp(blob: bytes, password) -> Track:
    return decode_payload(blob, password)[0]


def read_clp(path: Path, password: str) -> Track:
    if path.stat().st_size > MAX_FILE_BYTES:
        raise ClpError("CLP 文件超过 128 MiB 上限。")
    return decrypt_clp(path.read_bytes(), password)


def encrypt_clp(
    payload: dict[str, Any], password: str, *, salt: bytes | None = None, nonce: bytes | None = None
) -> bytes:
    """Exporter/test helper. Production callers leave salt and nonce random."""
    plain = json.dumps(payload, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
    _parse_payload(plain)
    salt = os.urandom(16) if salt is None else salt
    nonce = os.urandom(12) if nonce is None else nonce
    if len(salt) != 16 or len(nonce) != 12:
        raise ClpError("salt 或 nonce 长度错误。")
    header = MAGIC + struct.pack(">I", ITERATIONS) + salt + nonce
    return header + AESGCM(_key(password, salt)).encrypt(nonce, plain, header)
