from datetime import datetime, timezone
from pathlib import Path
from statistics import median
import os
import shutil
import uuid
import tempfile

from batch import fingerprint
from time_match import capture_utc_ms, parse_offset


def align_clock(camera_ms,phone_time,phone_zone):
    local=datetime.fromisoformat(phone_time)
    if local.tzinfo is not None:
        raise ValueError('请单独填写手机时区')
    instant=local.replace(tzinfo=parse_offset(phone_zone.strip()))
    return round(instant.timestamp()-camera_ms/1000,3)


def recommend_clock(files, exif, offset):
    samples=[]
    for path in files[:30]:
        try:
            meta=exif.metadata(Path(path))
            local,_=capture_utc_ms(meta,offset,0)
            day=meta['GPS:GPSDateStamp']
            h,m,s=meta['GPS:GPSTimeStamp'].split(':')
            gps=datetime.strptime(day,'%Y:%m:%d').replace(tzinfo=timezone.utc,hour=int(h),minute=int(m))
            samples.append(round(gps.timestamp()+float(s)-local/1000,3))
        except (KeyError,TypeError,ValueError,RuntimeError,OSError):
            continue
    if not samples:
        raise ValueError('前30张照片没有可用的GPS日期和时间')
    center=median(samples)
    if max(abs(item-center) for item in samples)>3:
        raise ValueError('样本时差不一致，请按相机或时区分组')
    return dict(seconds=round(center,3),count=len(samples))


def restore(entries):
    remaining=[]
    restored=0
    for photo,backup,before,after in entries:
        try:
            if fingerprint(backup)!=before or fingerprint(photo)!=after:
                remaining.append((photo,backup,before,after))
                continue
            with tempfile.NamedTemporaryFile(dir=photo.parent,delete=False) as tmp:
                stage=Path(tmp.name)
            try:
                shutil.copy2(backup,stage)
                if fingerprint(stage)!=before or fingerprint(photo)!=after:
                    raise ValueError('文件已变化')
                os.replace(stage,photo)
                restored+=1
            finally:
                stage.unlink(missing_ok=True)
        except (OSError,ValueError):
            remaining.append((photo,backup,before,after))
    entries[:]=remaining
    return dict(restored=restored,skipped=len(remaining))
